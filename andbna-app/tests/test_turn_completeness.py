# -*- coding: utf-8 -*-
"""host 端验证：说话完整度判断 + 同人攒批 + 多条连发（不装 app、不连 QQ、不真等）。

    cd andbna-app && python3 tests/test_turn_completeness.py

覆盖：
  1) _parse_turn_complete：YES/NO/中文/不可解析/裸 0-1 不误判
  2) 同人连发两条只回一次，且模型入参包含两条内容；同一批静默期到期只判一次
  3) 同人连发三条（间隔 1s）只调一次完整度判断
  4) 判断 NO 后无人继续发 → 判未说完后短静默窗口（8s）到期即回复，不再傻等 60 秒（只判一次）
  5) 判断 NO 后同人一直每隔 2 秒继续发 → 硬上限仍硬生效并回复
  6) 判断 NO 后同人补充第二句 → 重置静默窗口再判 YES 即刻回复（含两句）
  7) 判断返回不可解析 / 抛异常 / 超时 → 按「说完」处理并回复，不抛异常
  8) 不同发送者各自独立攒批、互不干扰
  9) multi_reply_enabled=False（开关关闭）→ 单条、不注入分段提示、不解析 <split>、零间隔
 10) multi_reply_enabled=True（默认开）→ 拆成 2~3 条连发，间隔严格落在 1~2 秒（打桩时钟验证），
     超过 3 段钳制为最多 3 条，模型不拆则单条且零间隔，每段独立走 sanitize_reply / _clean_reply
 14) 判 NO 后同人续发纯图片 → 不命中旧 NO 缓存，重新判完即回
 15) 完整度判断模型超时 → 按「说完」处理不干等
 16) _gated_turn 排除发言方（含跨 gid 发件箱反查的「其他bot」）避免总模型点回自己造成丢轮
 17) 直接 @ 本 bot 不被 _group_busy / _reply_delay 抢先误杀
"""
import asyncio
import json
import os
import shutil
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "app", "src", "main", "python"))

import bot_runner as br  # noqa: E402

APPID = "bot_turn_1"
GID = "group_turn_001"
TMP = tempfile.mkdtemp(prefix="turn_test_")
BASE = os.path.join(TMP, "localbot")
BOT = os.path.join(BASE, APPID)
RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append((name, bool(cond), str(detail)))
    print(("  PASS  " if cond else "  FAIL  ") + name + ((" :: " + str(detail)) if detail else ""))


class FakeAuthor(object):
    def __init__(self, oid, bot=False):
        self.member_openid = oid
        self.user_openid = oid
        self.id = oid
        self.bot = bot


class FakeApi(object):
    def __init__(self):
        self.sent = []

    async def post_group_message(self, **kw):
        self.sent.append(dict(kw))


API = FakeApi()


class FakeMsg(object):
    def __init__(self, mid, text, oid="user_A", mentions=None, gid=GID):
        self.id = mid
        self.content = text
        self.group_openid = gid
        self.author = FakeAuthor(oid, bot=False)
        self.mentions = mentions or []
        self.raw = {}
        self._api = API


def at_me():
    return [{"bot": True, "id": APPID, "is_you": True, "member_openid": APPID}]


class FakeClock(object):
    """确定性虚拟时钟：用预约队列推进时间与消息到达，绝不真等。"""

    def __init__(self):
        self.t = 0.0
        self.waits = []
        self.sleeps = []
        self._sched = []
        self._seq = 0

    def now(self):
        return self.t

    def at(self, fire_t, fn):
        self._seq += 1
        self._sched.append((float(fire_t), self._seq, fn))
        self._sched.sort(key=lambda x: (x[0], x[1]))

    async def wait(self, ev, timeout):
        t0 = self.t
        deadline = t0 + float(timeout)
        while True:
            if ev.is_set():
                self.waits.append((t0, float(timeout), True))
                return True
            idx = None
            for i, (ft, _s, _fn) in enumerate(self._sched):
                if ft <= deadline + 1e-9:
                    idx = i
                    break
            if idx is None:
                self.t = deadline
                self.waits.append((t0, float(timeout), False))
                return False
            ft, _s, fn = self._sched.pop(idx)
            if ft > self.t:
                self.t = ft
            res = fn()
            if asyncio.iscoroutine(res):
                await res
            if ev.is_set():
                self.waits.append((t0, float(timeout), True))
                return True

    async def multi_sleep(self, sec):
        self.sleeps.append(float(sec))
        self.t += float(sec)


CLOCK = FakeClock()
JUDGE_CALLS = []
REPLY_MSGS = []
STATE = {
    "judge_fn": lambda prompt: "YES",
    "reply_fn": lambda msgs: "收到啦。",
}


def fake_llm(conf, messages, max_tokens=400, temperature=0.9):
    """区分完整度判断调用与主回复调用。"""
    if len(messages) == 1 and messages[0].get("role") == "user" and "是否已经把要说的话说完了" in (messages[0].get("content") or "") or \
       (len(messages) == 1 and "该成员刚才发的内容" in (messages[0].get("content") or "")):
        prompt = messages[0]["content"]
        JUDGE_CALLS.append((CLOCK.now(), prompt))
        return STATE["judge_fn"](prompt)
    REPLY_MSGS.append(messages)
    return STATE["reply_fn"](messages)


def write_llm(**over):
    conf = {
        "api": "http://127.0.0.1:9/chat/completions",
        "key": "test-key",
        "model": "deepseek-chat",
        "judge_model": "",
        "web_search_enabled": False,
        "gate_enabled": False,
        "reply_delay_min_ms": 0,
        "reply_delay_max_ms": 0,
        "log_level": "detail",
    }
    conf.update(over)
    with open(os.path.join(BASE, "llm.json"), "w", encoding="utf-8") as f:
        json.dump(conf, f, ensure_ascii=False)


def reset(**llm_over):
    global API, CLOCK
    API = FakeApi()
    CLOCK = FakeClock()
    JUDGE_CALLS[:] = []
    REPLY_MSGS[:] = []
    STATE["judge_fn"] = lambda prompt: "YES"
    STATE["reply_fn"] = lambda msgs: "收到啦。"
    br._base_dir = BASE
    br._turn_batches.clear()
    br._turn_verdicts.clear()
    br._turn_clock = CLOCK.now
    br._turn_wait_fn = CLOCK.wait
    br._TURN_SILENCE_SEC = 2.5
    br._TURN_NO_WAIT_SEC = 8.0
    br._TURN_JUDGE_TIMEOUT = 8.0
    br._TURN_SKIP_ON_AT = False   # 本文件测攒批；@ 直回的新行为见文件末尾 13
    br._TURN_MAX_WAIT_SEC = 60.0
    br._multi_sleep = CLOCK.multi_sleep
    br._call_llm_sync = fake_llm
    br._seen_set.clear()
    del br._seen_ids[:]
    br._dedup.clear()
    br._outbox.clear()
    br._rate.clear()
    br._intent.clear()
    br._mute.clear()
    br._send_seq.clear()
    br._gate_state["ctx"].clear()
    br._gate_state["human"].clear()
    br._state["log"][:] = []
    br._autochat["on"] = False
    br._autochat_override.clear()
    br._register_self_id(APPID, APPID)
    # 清空本 bot 记忆避免跨用例串台
    mem_path = os.path.join(BOT, "memory.json")
    if os.path.exists(mem_path):
        os.remove(mem_path)
    write_llm(**llm_over)


def logs():
    return list(br._state["log"])


def main():
    os.makedirs(BOT, exist_ok=True)
    with open(os.path.join(BOT, "persona_name.txt"), "w", encoding="utf-8") as f:
        f.write("猫娘\n")
    with open(os.path.join(BOT, "phrases.json"), "w", encoding="utf-8") as f:
        json.dump({"aliases": {"master": "主人", "others": "小伙伴"}}, f, ensure_ascii=False)

    # ── 1. 解析器：YES/NO/中文/不可解析/裸 0-1 ─────────────────────
    yes_cases = ["YES", "yes.", "True", "说完了", "已说完", "完整", "Y"]
    no_cases = ["NO", "no!", "False", "没说完", "还没说完", "未说完", "还在说", "不完整", "N"]
    none_cases = ["", "0", "1", "Need decide.", "我不太确定", "……"]
    check("1a 解析 YES 各写法", all(br._parse_turn_complete(x) is True for x in yes_cases),
          [(x, br._parse_turn_complete(x)) for x in yes_cases])
    check("1b 解析 NO 各写法", all(br._parse_turn_complete(x) is False for x in no_cases),
          [(x, br._parse_turn_complete(x)) for x in no_cases])
    check("1c 不可解析（含裸 0/1）→ None",
          all(br._parse_turn_complete(x) is None for x in none_cases),
          [(x, br._parse_turn_complete(x)) for x in none_cases])

    # ── 2. 同人连发两条 → 只回一次，包含两条内容，只判一次 ─────────
    reset()
    m1 = FakeMsg("t2_1", "帮我看看这个方案", oid="user_A", mentions=at_me())
    m2 = FakeMsg("t2_2", "明天上午十点能交吗", oid="user_A")  # 第二条没 @ 也能并入同人进行中批次
    CLOCK.at(1.0, lambda: br._handle_group(APPID, BOT, m2, "群消息(新事件)"))
    asyncio.run(br._handle_group(APPID, BOT, m1, "群@"))
    last_user_in = REPLY_MSGS[-1][-1]["content"] if REPLY_MSGS else ""
    check("2a 同人连发两条 → 只回一次", len(API.sent) == 1, "posts=%d" % len(API.sent))
    check("2b 回复入参包含两条内容",
          "帮我看看这个方案" in last_user_in and "明天上午十点能交吗" in last_user_in,
          "in=%r" % last_user_in)
    check("2c 同一批静默到期只调 1 次判断，且在 t=3.5s 触发",
          len(JUDGE_CALLS) == 1 and abs(JUDGE_CALLS[0][0] - 3.5) < 1e-6,
          "calls=%s" % [(round(t, 2), p[-40:]) for t, p in JUDGE_CALLS])
    check("2d 判断提示词同时带上两条消息",
          "帮我看看这个方案" in JUDGE_CALLS[0][1] and "明天上午十点能交吗" in JUDGE_CALLS[0][1],
          JUDGE_CALLS[0][1][-60:])

    # ── 3. 同人连发三条（t=0, 1, 2）→ 静默到期只判 1 次 ────────────
    reset()
    br._autochat["on"] = True
    br.set_reply_judge("random", 1.0)
    a1 = FakeMsg("t3_1", "我刚买了", oid="user_B")
    a2 = FakeMsg("t3_2", "一把机械键盘", oid="user_B")
    a3 = FakeMsg("t3_3", "敲起来声音真好听", oid="user_B")
    CLOCK.at(1.0, lambda: br._handle_group(APPID, BOT, a2, "群消息(新事件)"))
    CLOCK.at(2.0, lambda: br._handle_group(APPID, BOT, a3, "群消息(新事件)"))
    asyncio.run(br._handle_group(APPID, BOT, a1, "群消息(新事件)"))
    u3 = REPLY_MSGS[-1][-1]["content"] if REPLY_MSGS else ""
    check("3a 同人连发三条 → 只判 1 次、只回 1 次、含全部三条",
          len(JUDGE_CALLS) == 1 and len(API.sent) == 1 and
          all(s in u3 for s in ("我刚买了", "一把机械键盘", "敲起来声音真好听")),
          "judge=%d posts=%d t=%.1f" % (len(JUDGE_CALLS), len(API.sent), CLOCK.now()))

    # ── 4. 判断 NO 后无人继续发 → 静默 8s 无补充即回复（不再傻等 60s）──
    reset()
    STATE["judge_fn"] = lambda p: "NO"
    m4 = FakeMsg("t4_1", "我跟你说个事", oid="user_C", mentions=at_me())
    asyncio.run(br._handle_group(APPID, BOT, m4, "群@"))
    check("4a 判 NO 后无人续发 → 静默 8s 到期（t=10.5s）即回复，不等 60s",
          len(API.sent) == 1 and abs(CLOCK.now() - 10.5) < 1e-6,
          "posts=%d clock=%.2f" % (len(API.sent), CLOCK.now()))
    check("4b 无人续发期间不反复空转调模型（只判 1 次）",
          len(JUDGE_CALLS) == 1, "judge_calls=%d" % len(JUDGE_CALLS))
    check("4c 日志记录判未说完后静默无补充按说完处理",
          any("判未说完后静默" in x for x in logs()), logs()[-4:])

    # ── 5. 有人每隔 2 秒一直发 → 60 秒硬上限仍硬生效，绝不永不回复 ──
    reset()
    STATE["judge_fn"] = lambda p: "NO"
    m5_0 = FakeMsg("t5_0", "第0句", oid="user_spam", mentions=at_me())
    for k in range(1, 35):
        mk = FakeMsg("t5_%d" % k, "第%d句" % k, oid="user_spam")
        CLOCK.at(k * 2.0, lambda msg=mk: br._handle_group(APPID, BOT, msg, "群消息(新事件)"))
    asyncio.run(br._handle_group(APPID, BOT, m5_0, "群@"))
    check("5a 持续每隔 2 秒续发 → 60 秒硬上限照常生效并回复",
          len(API.sent) == 1 and abs(CLOCK.now() - 60.0) < 1e-6,
          "posts=%d clock=%.2f judge_calls=%d" % (len(API.sent), CLOCK.now(), len(JUDGE_CALLS)))

    # ── 6. 判 NO 后 10s 同人补充第二句 → 重置静默窗口再判 YES 即回 ─
    reset()
    verdicts = iter(["NO", "YES"])
    STATE["judge_fn"] = lambda p: next(verdicts, "YES")
    m6_1 = FakeMsg("t6_1", "对了跟你说", oid="user_D", mentions=at_me())
    m6_2 = FakeMsg("t6_2", "明天项目提前上线", oid="user_D")
    CLOCK.at(10.0, lambda: br._handle_group(APPID, BOT, m6_2, "群消息(新事件)"))
    asyncio.run(br._handle_group(APPID, BOT, m6_1, "群@"))
    u6 = REPLY_MSGS[-1][-1]["content"] if REPLY_MSGS else ""
    check("6a 判 NO 后同人补充 → 12.5s 判 YES 立刻回（不用等 60s）",
          len(API.sent) == 1 and len(JUDGE_CALLS) == 2 and abs(CLOCK.now() - 12.5) < 1e-6,
          "posts=%d judge=%d clock=%.2f" % (len(API.sent), len(JUDGE_CALLS), CLOCK.now()))
    check("6b 合并了补充前后的两条内容",
          "对了跟你说" in u6 and "明天项目提前上线" in u6, "in=%r" % u6)

    # ── 7. 返回不可解析 / 抛异常 → 按「说完」回复，不抛异常 ─────────
    reset()
    STATE["judge_fn"] = lambda p: "嗯我想想看不太确定"
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("t7_1", "今晚吃火锅吗", oid="user_E", mentions=at_me()), "群@"))
    check("7a 不可解析输出 → 按说完回复且日志写明",
          len(API.sent) == 1 and any("解析不出 YES/NO" in x for x in logs()),
          "posts=%d logs=%s" % (len(API.sent), logs()[-3:]))

    reset()
    def boom(p):
        raise RuntimeError("judge timeout")
    STATE["judge_fn"] = boom
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("t7_2", "今晚吃火锅吗", oid="user_E2", mentions=at_me()), "群@"))
    check("7b 判断抛异常 → 不抛异常、按说完回复",
          len(API.sent) == 1, "posts=%d" % len(API.sent))

    # ── 8. 不同发送者各自独立攒批 ─────────────────────────────────
    reset()
    # 用真实 0s 静默检验同群两个不同发送者不会混批
    br._TURN_SILENCE_SEC = 0.0
    m8_a = FakeMsg("t8_a", "我是甲的消息", oid="user_X", mentions=at_me())
    m8_b = FakeMsg("t8_b", "我是乙的消息", oid="user_Y", mentions=at_me())

    async def both_users():
        await asyncio.gather(
            br._handle_group(APPID, BOT, m8_a, "群@"),
            br._handle_group(APPID, BOT, m8_b, "群@"),
        )
    asyncio.run(both_users())
    ins8 = [m[-1]["content"] for m in REPLY_MSGS]
    check("8a 同群不同发送者各自独立回复、内容不混",
          len(API.sent) == 2 and len(ins8) == 2 and
          any("我是甲的消息" in s and "我是乙的消息" not in s for s in ins8) and
          any("我是乙的消息" in s and "我是甲的消息" not in s for s in ins8),
          "posts=%d ins=%s" % (len(API.sent), ins8))

    # ── 9. 多条连发开关关闭 → 单条、不注入提示、不解析 <split> ──────
    reset(multi_reply_enabled=False)
    STATE["reply_fn"] = lambda msgs: "第一句<split>第二句"
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("t9_1", "聊聊呗", oid="user_M1", mentions=at_me()), "群@"))
    sys9 = ("\n\n".join(m["content"] for m in REPLY_MSGS[-1] if m.get("role") == "system")
            if REPLY_MSGS else "")
    check("9a 开关关闭 → 只发 1 条且保留原文不解析 <split>",
          len(API.sent) == 1 and API.sent[0]["content"] == "第一句<split>第二句",
          "sent=%s" % [s.get("content") for s in API.sent])
    check("9b 开关关闭 → system prompt 不注入分段提示且零段间等待",
          "<split>" not in sys9 and len(CLOCK.sleeps) == 0,
          "has_hint=%s sleeps=%s" % ("<split>" in sys9, CLOCK.sleeps))
    check("9c _multi_reply_on 读取 false 生效，缺键默认 true",
          br._multi_reply_on(BASE) is False, "val=%s" % br._multi_reply_on(BASE))

    # ── 10. 多条连发开关开启（默认开）→ 拆段逐发、间隔 1~2 秒 ────────
    reset()  # 不写 multi_reply_enabled → 默认开
    check("10a llm.json 缺省 multi_reply_enabled 默认开",
          br._multi_reply_on(BASE) is True and br._llm_conf(BASE)["multi_reply_enabled"] is True,
          br._multi_reply_on(BASE))
    STATE["reply_fn"] = lambda msgs: "先说第一句<split>再补第二句<split>最后第三句"
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("t10_1", "说说看", oid="user_M2", mentions=at_me()), "群@"))
    sys10 = ("\n\n".join(m["content"] for m in REPLY_MSGS[-1] if m.get("role") == "system")
             if REPLY_MSGS else "")
    contents10 = [s.get("content") for s in API.sent]
    seqs10 = [s.get("msg_seq") for s in API.sent]
    check("10b 开启时注入分段提示并拆成 3 条逐条发送",
          "<split>" in sys10 and contents10 == ["先说第一句", "再补第二句", "最后第三句"],
          "contents=%s" % contents10)
    check("10c 同一 msg_id 自动递增 msg_seq (1, 2, 3)",
          seqs10 == [1, 2, 3], "seqs=%s" % seqs10)
    check("10d 段间间隔共 2 次，落在 [1.2, 3.0] 秒且逐条递增（打桩时钟未真等）",
          len(CLOCK.sleeps) == 2
          and all(1.2 <= g <= 3.0 for g in CLOCK.sleeps)
          and CLOCK.sleeps[1] > CLOCK.sleeps[0],
          "sleeps=%s" % [round(g, 3) for g in CLOCK.sleeps])

    # ── 11. 超过 3 段钳制为最多 3 条；模型不拆则单条零间隔 ───────────
    reset()
    STATE["reply_fn"] = lambda msgs: "一<split>二<split>三<split>四"
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("t11_1", "说四句", oid="user_M3", mentions=at_me()), "群@"))
    check("11a 超过 3 段 → 最多发 3 条，第 3 条合并余下内容",
          len(API.sent) == 3 and API.sent[2]["content"] == "三 四" and len(CLOCK.sleeps) == 2,
          "sent=%s sleeps=%d" % ([s.get("content") for s in API.sent], len(CLOCK.sleeps)))

    reset()
    STATE["reply_fn"] = lambda msgs: "一句话就够了。"
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("t11_2", "简单说", oid="user_M4", mentions=at_me()), "群@"))
    check("11b 模型未拆分 → 单条发送且零段间等待",
          len(API.sent) == 1 and API.sent[0]["content"] == "一句话就够了。" and len(CLOCK.sleeps) == 0,
          "sent=%s sleeps=%s" % ([s.get("content") for s in API.sent], CLOCK.sleeps))

    # ── 12. 每段各自过 sanitize_reply / _clean_reply / 称呼兜底 ─────
    reset()
    long_seg = "这是一段非常长的回复内容。" * 15  # 远超 120 字
    STATE["reply_fn"] = lambda msgs: (
        "思考：我要简短回答。主人你好呀<split>" + long_seg + "<split>不要过长，1-2句。end"
    )
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("t12_1", "哈喽", oid="guest_999", mentions=at_me()), "群@"))
    c12 = [s.get("content") for s in API.sent]
    check("12a 每段独立清洗：思考剥掉、主人替换、超 60 字再切一刀且每段 ≤60、纯指令段丢弃",
          2 <= len(c12) <= 3 and c12[0] == "小伙伴你好呀"
          and all(len(x) <= 60 for x in c12) and "思考" not in c12[0],
          "sent=%s lens=%s" % (c12, [len(x) for x in c12]))

    # ── 13. 被 @ 直接回：跳过攒批/完整度判断（新行为） ───────────
    reset()
    br._TURN_SKIP_ON_AT = True
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("t13_1", "在吗", oid="user_Z", mentions=at_me()), "群@"))
    check("13a 被 @ 直接回：不调完整度判断、不等静默",
          len(API.sent) == 1 and len(JUDGE_CALLS) == 0,
          "posts=%d judge=%d" % (len(API.sent), len(JUDGE_CALLS)))

    # ── 14. 判 NO 后同人续发纯图 → 不命中旧 NO 缓存，重新判 YES 即回 ─
    reset()
    v14 = iter(["NO", "YES"])
    STATE["judge_fn"] = lambda p: next(v14, "YES")
    m14_1 = FakeMsg("t14_1", "因为我关了", oid="user_img", mentions=at_me())
    m14_2 = FakeMsg("t14_2", "", oid="user_img")
    m14_2.attachments = [{"url": "http://127.0.0.1:9/a.png", "content_type": "image/png", "filename": "a.png"}]
    CLOCK.at(5.0, lambda: br._handle_group(APPID, BOT, m14_2, "群消息(新事件)"))
    asyncio.run(br._handle_group(APPID, BOT, m14_1, "群@"))
    check("14a 续发纯图片不命中旧 NO 缓存：二次判定且带上图片占位、7.5s 即回",
          len(API.sent) == 1 and len(JUDGE_CALLS) == 2
          and abs(CLOCK.now() - 7.5) < 1e-6
          and "发了一张图片" in JUDGE_CALLS[1][1],
          "posts=%d judge=%d clock=%.2f p2=%r" % (
              len(API.sent), len(JUDGE_CALLS), CLOCK.now(),
              JUDGE_CALLS[1][1][-50:] if len(JUDGE_CALLS) > 1 else ""))

    # ── 15. 完整度判断模型超时 → 按「说完」处理，不卡死 ───────────
    reset()
    import time as _time
    br._TURN_JUDGE_TIMEOUT = 0.05
    def slow_judge(p):
        _time.sleep(0.2)
        return "NO"
    STATE["judge_fn"] = slow_judge
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("t15_1", "慢判定测试", oid="user_to", mentions=at_me()), "群@"))
    check("15a 完整度判断超时按说完处理且立刻回复",
          len(API.sent) == 1 and abs(CLOCK.now() - 2.5) < 1e-6
          and any("完整度判断超时" in x for x in logs()),
          "posts=%d clock=%.2f logs=%s" % (len(API.sent), CLOCK.now(), logs()[-4:]))

    # ── 16. _gated_turn 排除刚发这条消息的本机 bot（含发件箱反查）──
    reset(gate_enabled=True)
    bot2 = os.path.join(BASE, "bot_turn_2")
    os.makedirs(bot2, exist_ok=True)
    with open(os.path.join(bot2, "persona_name.txt"), "w", encoding="utf-8") as f:
        f.write("龙娘\n")
    with open(os.path.join(TMP, "localbots.json"), "w", encoding="utf-8") as f:
        json.dump([
            {"appid": APPID, "name": "猫娘", "enabled": True},
            {"appid": "bot_turn_2", "name": "龙娘", "enabled": True},
        ], f, ensure_ascii=False)
    br._bots[APPID] = {"appid": APPID, "alive": True, "gen": 1}
    br._bots["bot_turn_2"] = {"appid": "bot_turn_2", "alive": True, "gen": 1}
    br._roster_cache["stamp"] = None
    br._autochat["on"] = True
    br._gate_rec.clear()
    # 模拟 bot_turn_2 刚发了这条消息（但跨 bot 收回来时 from_name 认不出，叫「其他bot」）
    msg_from_other = "这下真是字面意义上的六倍消耗了"
    br._note_sent("bot_turn_2", "other_gid_x", msg_from_other)
    seen_cands = []
    real_gate_decide = br._gate_decide

    async def spy_gate_decide(aid, g, txt, gconf, roster, lv, gkey=None):
        seen_cands.append([r["name"] for r in roster])
        return {"action": "skip", "bot": "", "why": "test"}

    br._gate_decide = spy_gate_decide
    try:
        m16 = FakeMsg("t16_1", msg_from_other, oid="unknown_bot_oid")
        m16.author.bot = True
        asyncio.run(br._gated_turn(
            APPID, BOT, m16, GID, "其他bot", msg_from_other,
            br._gate_conf(BASE), br._enabled_roster(BASE), "猫娘",
        ))
    finally:
        br._gate_decide = real_gate_decide
        br._bots.clear()
        br._roster_cache["stamp"] = None
    check("16a _gated_turn 通过发件箱反查剔除发言方，总模型候选只剩能接话的 bot",
          seen_cands == [["猫娘"]], "seen_cands=%s" % (seen_cands,))

    # ── 17. 直接 @ 本 bot 不被 _group_busy / _reply_delay 误杀 ───────
    reset(gate_enabled=True, reply_delay_min_ms=0, reply_delay_max_ms=0)
    br._TURN_SKIP_ON_AT = True
    # 模拟另一只 bot 刚在 _reply 期间对同一去 @ 正文发过言（写进 _speech_mark）
    real_reply17 = br._reply

    async def busy_during_reply(aid, bdir, key, who, incoming, images=None, extra_sys=""):
        br._speech_mark(br._session_key("吃什么"), "other_bot", "Gemini", "刚说完鱼片")
        return "在纠结吃豆沙包还是奶黄包呢"

    br._reply = busy_during_reply
    try:
        m17 = FakeMsg("t17_1", "吃什么", oid="user_at_busy", mentions=at_me())
        asyncio.run(br._handle_group(APPID, BOT, m17, "群@"))
    finally:
        br._reply = real_reply17
    check("17a 直接 @ 本 bot 即使同文 3s 内有别家发言也不被群级互斥误杀",
          len(API.sent) == 1 and "豆沙包" in API.sent[0].get("content", ""),
          "sent=%s" % [s.get("content") for s in API.sent])

    shutil.rmtree(TMP, ignore_errors=True)
    ok = sum(1 for _n, c, _d in RESULTS if c)
    bad = [n for n, c, _d in RESULTS if not c]
    print("==== 说话完整度 + 多条连发：%d/%d 通过 ====" % (ok, len(RESULTS)))
    if bad:
        print("失败：%s" % "，".join(bad))
    return 0 if ok == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
