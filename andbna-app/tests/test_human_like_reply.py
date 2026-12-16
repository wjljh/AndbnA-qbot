# -*- coding: utf-8 -*-
"""host 端验证：让 bot 说话更像真人的六项改动 + 开关关闭态向后兼容。

    cd andbna-app && python3 tests/test_human_like_reply.py

覆盖：
  1) 结构兜底拆条：未写 <split> 且 ≥40 字、≥2 个句末标点 → 拆 2~3 条；
     括号/引号/代码块内标点不切；不满足条件保持一条原样；关闭多条连发零变化
  2) 去末尾句号：分段（含 <split> 拆出）去结尾 。/.（含连续多个），保留 ？！…~，全句号不清空
  3) 间隔：基准 1.2~2.0s，第 n 条（n>=2）乘 1.25**(n-2)，上限 3.0s，日志打印真实值
  4) 非点名自动接话二次意愿抽签：保守 0.60 / 标准 0.85 / 积极 0.95；
     @、叫名字、# 指令、私聊不抽样；抽签失败记简洁/详细两档「判定」日志；random 模式不叠加
  5) 单条上限收到 60 字：超 60 字且能按标点切再切一刀（仍受最多 3 条限制）
  6) _CHAT_RULES 含新增硬约束且保留原有规则与 _NO_ECHO 结尾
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

APPID = "bot_hl_1"
GID = "group_hl_001"
TMP = tempfile.mkdtemp(prefix="human_like_test_")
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
        self.c2c_sent = []

    async def post_group_message(self, **kw):
        self.sent.append(dict(kw))

    async def post_c2c_message(self, **kw):
        self.c2c_sent.append(dict(kw))


API = FakeApi()


class FakeMsg(object):
    def __init__(self, mid, text, oid="user_H1", mentions=None, gid=GID):
        self.id = mid
        self.content = text
        self.group_openid = gid
        self.author = FakeAuthor(oid, bot=False)
        self.mentions = mentions or []
        self.raw = {}
        self._api = API


def at_me():
    return [{"bot": True, "id": APPID, "is_you": True, "member_openid": APPID}]


SLEEPS = []


async def fake_sleep(sec):
    SLEEPS.append(float(sec))


async def instant_wait(ev, timeout):
    return ev.is_set()


def write_llm(**over):
    conf = {
        "api": "http://127.0.0.1:9/chat/completions",
        "key": "test-key",
        "model": "deepseek-chat",
        "judge_model": "",
        "judge_level": "normal",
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
    global API
    API = FakeApi()
    SLEEPS[:] = []
    br._base_dir = BASE
    br._turn_batches.clear()
    br._turn_wait_fn = instant_wait
    br._TURN_SILENCE_SEC = 0.0
    br._multi_sleep = fake_sleep
    br._multi_rand = br.random.uniform
    br._judge_willing_rand = br.random.random
    br._judge["mode"] = "llm"
    br._judge["prob"] = 1.0
    br._autochat["on"] = False
    br._autochat_override.clear()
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
    br._state["log_simple"][:] = []
    br._state["log_detail"][:] = []
    br._log_level_cache.clear()
    br._register_self_id(APPID, APPID)
    mem_path = os.path.join(BOT, "memory.json")
    if os.path.exists(mem_path):
        os.remove(mem_path)
    write_llm(**llm_over)


def main():
    os.makedirs(BOT, exist_ok=True)
    with open(os.path.join(BOT, "persona_name.txt"), "w", encoding="utf-8") as f:
        f.write("阿青")
    with open(os.path.join(BOT, "persona.txt"), "w", encoding="utf-8") as f:
        f.write("你是阿青，说话随意简短。")

    # ── 1) 结构兜底拆条 ──────────────────────────────────────────
    # 1a: ≥40 字且含 ≥2 个句末标点 → 拆 2~3 条
    long_3 = (
        "今天下午突然下了好大一场雨，我连伞都没带就被淋透了。"
        "回去洗了个热水澡才缓过来！你那边现在还下着吗？"
    )
    segs = br._split_reply_segments(long_3)
    check("1a 未写 <split> 且 ≥40 字 + ≥2 句末标点 → 拆为 3 条",
          len(segs) == 3
          and segs[0] == "今天下午突然下了好大一场雨，我连伞都没带就被淋透了"
          and segs[1] == "回去洗了个热水澡才缓过来！"
          and segs[2] == "你那边现在还下着吗？",
          segs)

    # 1b: 超过 3 句 → 最多 3 条（均衡合并）
    long_5 = (
        "第一句先说说今天的事。"
        "第二句补充一点背景。"
        "第三句讲下我怎么看！"
        "第四句顺便问问你？"
        "第五句最后收个尾。"
    )
    segs5 = br._split_reply_segments(long_5)
    check("1b 5 句无 <split> → 最多拆为 3 条",
          2 <= len(segs5) <= 3 and all(len(x) <= 60 for x in segs5),
          segs5)

    # 1c: 括号 / 引号 / 代码块内标点不当分隔
    quoted = (
        "他刚才跟我说“今天天气真好。我们去公园吧！你觉得呢？”"
        "（我心里想：这人怎么这么积极？算了不管他！）然后他自己就出门了。"
    )
    segs_q = br._split_reply_segments(quoted)
    check("1c 引号和括号内标点不当分隔 → 仅 1 个外部句末标点不拆",
          len(segs_q) == 1, segs_q)

    fenced = (
        "给你看个例子 ```a。b！c？``` 还有行内 `x! y? z。` "
        "这些里面的标点都不算，外面其实只有最后这一句结束。"
    )
    check("1d 代码块与行内代码内标点不当分隔 → _can_fallback_split 为 False",
          br._can_fallback_split(fenced) is False,
          br._find_punct_breaks(fenced, br._SENT_END_CHARS, allow_multi_dot=True))

    # 1e: 不设 40 字门槛：短句出现 ≥2 个句末标点也拆；仅 1 个句末标点保持一条原样
    short_2 = "第一句。第二句。"
    check("1e 不设 40 字门槛：短句 ≥2 个句末标点即拆为 2 条",
          br._split_reply_segments(short_2) == ["第一句", "第二句"],
          br._split_reply_segments(short_2))
    short_1 = "只有这一句。"
    check("1e2 仅 1 个句末标点 → 保持一条原样",
          br._split_reply_segments(short_1) == [short_1],
          br._split_reply_segments(short_1))

    one_punct_long = "这是一句超过四十个字但是通篇只有逗号和最后一个句号的长句子，看看会不会被误拆成两条。"
    check("1f ≥40 字但仅 1 个句末标点 → 不拆",
          br._can_fallback_split(one_punct_long) is False,
          len(one_punct_long))

    # 1g: 端到端：多条连发开 → 走兜底拆条；多条连发关 → 零行为变化（原样单条，保留句号）
    reset(multi_reply_enabled=True)
    br._call_llm_sync = lambda conf, msgs, mt=400, tp=0.9: (
        "YES" if len(msgs) == 1 and "该成员刚才发的内容" in (msgs[0].get("content") or "") else long_3
    )
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("m1_on", "下雨了", mentions=at_me()), "群@"))
    check("1g 多条连发开 → 端到端兜底拆成 3 条发送",
          len(API.sent) == 3 and API.sent[0]["content"].endswith("淋透了")
          and API.sent[1]["content"].endswith("！"),
          [s["content"] for s in API.sent])

    reset(multi_reply_enabled=False)
    br._call_llm_sync = lambda conf, msgs, mt=400, tp=0.9: (
        "YES" if len(msgs) == 1 and "该成员刚才发的内容" in (msgs[0].get("content") or "") else long_3
    )
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("m1_off", "下雨了", mentions=at_me()), "群@"))
    check("1h 多条连发关 → 保持单条原样且零段间等待（向后兼容）",
          len(API.sent) == 1 and API.sent[0]["content"] == long_3 and len(SLEEPS) == 0,
          (len(API.sent), API.sent[0]["content"] if API.sent else "", SLEEPS))

    # ── 2) 去末尾句号 ────────────────────────────────────────────
    p_in = "先这样吧。。。<split>好啊...<split>真的吗？！"
    p_out = br._split_reply_segments(p_in)
    check("2a 去结尾连续 。/.，保留 ？！",
          p_out == ["先这样吧", "好啊", "真的吗？！"], p_out)

    p_keep = "先这样…<split>行呀~<split>..."
    p_keep_out = br._split_reply_segments(p_keep)
    check("2b 保留 … 和 ~，纯句点去完为空则保留原样",
          p_keep_out == ["先这样…", "行呀~", "..."]
          and br._strip_trailing_period("。") == "。"
          and br._strip_trailing_period("。。。") == "。。。",
          p_keep_out)

    # ── 3) 间隔：1.2~3.0 秒，逐条递增 ────────────────────────────
    check("3a _multi_gap 公式与 3.0s 上限",
          abs(br._multi_gap(2, base=1.6) - 1.6) < 1e-9
          and abs(br._multi_gap(3, base=1.6) - 2.0) < 1e-9
          and abs(br._multi_gap(4, base=1.6) - 2.5) < 1e-9
          and abs(br._multi_gap(5, base=1.6) - 3.0) < 1e-9
          and abs(br._multi_gap(6, base=2.0) - 3.0) < 1e-9,
          [br._multi_gap(k, base=1.6) for k in (2, 3, 4, 5)])

    reset(multi_reply_enabled=True)
    br._multi_rand = lambda a, b: 1.6  # 固定基准检验精确递增与日志
    br._call_llm_sync = lambda conf, msgs, mt=400, tp=0.9: (
        "YES" if len(msgs) == 1 and "该成员刚才发的内容" in (msgs[0].get("content") or "")
        else "第一句。<split>第二句。<split>第三句。"
    )
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("m3_1", "聊聊", mentions=at_me()), "群@"))
    detail_logs = list(br._state["log_detail"])
    check("3b 群发 3 条间隔逐条递增（1.60 → 2.00）且日志打印真实值",
          len(SLEEPS) == 2
          and abs(SLEEPS[0] - 1.6) < 1e-9 and abs(SLEEPS[1] - 2.0) < 1e-9
          and any("等待 1.60 秒" in x for x in detail_logs)
          and any("等待 2.00 秒" in x for x in detail_logs),
          (SLEEPS, [x for x in detail_logs if "等待" in x]))

    # ── 4) 非点名自动接话的二次意愿抽签 ──────────────────────────
    # 4a: 三档阈值（保守 0.60 / 标准 0.85 / 积极 0.95）
    reset()
    br._call_llm_sync = lambda conf, msgs, mt=400, tp=0.9: "1"
    jconf = {"model": "stub-m", "judge_level": "normal"}
    probs = [("conservative", 0.60), ("normal", 0.85), ("eager", 0.95)]
    ok_4a = True
    for lv, th in probs:
        br._judge_willing_rand = lambda v=th - 0.01: v
        hit_pass = asyncio.run(br._should_reply(jconf, "今天吃啥", lv, appid=APPID))
        br._judge_willing_rand = lambda v=th + 0.01: v
        hit_fail = asyncio.run(br._should_reply(jconf, "今天吃啥", lv, appid=APPID))
        if not (hit_pass is True and hit_fail is False):
            ok_4a = False
    check("4a 三档二次意愿阈值生效（0.60 / 0.85 / 0.95）", ok_4a, probs)

    # 4b: 抽签失败记「判定」日志（简洁档一句话 + 详细档写清档位与随机数）
    reset()
    br._call_llm_sync = lambda conf, msgs, mt=400, tp=0.9: "1"
    br._judge_willing_rand = lambda: 0.912
    hit_miss = asyncio.run(br._should_reply(jconf, "今天吃啥", "normal", appid=APPID))
    s_logs = [x for x in br._state["log_simple"] if "意愿抽签未中" in x]
    d_logs = [x for x in br._state["log_detail"] if "意愿抽签未中" in x]
    check("4b 抽签失败 → 返回 False，简洁档一句话、详细档含档位与随机数",
          hit_miss is False and len(s_logs) == 1 and "0.912" not in s_logs[0]
          and len(d_logs) == 1 and "normal 档" in d_logs[0] and "0.912" in d_logs[0],
          (s_logs, d_logs))

    # 4c: # 指令不抽样（即使 roll=0.999 仍返回 True）
    reset()
    br._call_llm_sync = lambda conf, msgs, mt=400, tp=0.9: "1"
    br._judge_willing_rand = lambda: 0.999
    hit_cmd = asyncio.run(br._should_reply(jconf, "#时间", "conservative", appid=APPID))
    check("4c # 指令类不抽样 → 100% 放行", hit_cmd is True, hit_cmd)

    # 4d: 被 @ / 叫名字 / 私聊不抽样（即使 roll=0.999 仍 100% 回）
    reset()
    br._autochat["on"] = True
    br._judge_willing_rand = lambda: 0.999
    br._call_llm_sync = lambda conf, msgs, mt=400, tp=0.9: (
        "YES" if len(msgs) == 1 and "该成员刚才发的内容" in (msgs[0].get("content") or "")
        else ("1" if len(msgs) == 1 else "我在呢")
    )
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("m4_at", "在吗", mentions=at_me()), "群@"))
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("m4_name", "阿青在吗"), "群消息(新事件)"))
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("m4_auto", "今天好冷啊"), "群消息(新事件)"))
    check("4d 被 @ 与叫名字 100% 回；非点名自动接话抽签未中则不回",
          len(API.sent) == 2 and any("意愿抽签未中" in x for x in br._state["log_detail"]),
          (len(API.sent), [s["content"] for s in API.sent]))

    # 4e: 判定模式为 random 时保持原逻辑不叠加抽签
    reset()
    br._judge["mode"] = "random"
    br._judge["prob"] = 1.0
    br._judge_willing_rand = lambda: 0.999  # 若被误叠则会变 False
    hit_rand = asyncio.run(br._should_reply(jconf, "随便聊聊", "conservative", appid=APPID))
    check("4e random 模式不叠加二次意愿抽签",
          hit_rand is True and not any("意愿抽签" in x for x in br._state["log_detail"]),
          hit_rand)

    # 4f: 走真实私聊入口 _handle_c2c，不经过 _should_reply 二次抽签
    reset()
    br._judge_willing_rand = lambda: 0.999
    br._call_llm_sync = lambda conf, msgs, mt=400, tp=0.9: "私聊收到了"
    asyncio.run(br._handle_c2c(APPID, BOT, FakeMsg("c2c4f", "晚上好", oid="USER_C2C_1")))
    c2c_say = API.c2c_sent[-1].get("content") if API.c2c_sent else ""
    check("4f 私聊入口不受二次意愿抽签影响 → 100% 产出回复",
          c2c_say == "私聊收到了" and not any("意愿抽签" in x for x in br._state["log_detail"]),
          c2c_say)

    # ── 5) 单条上限收到 60 字 + 超 60 字按标点再切一刀（上限 3 条）──
    over60_two = (
        "第一条短句。"
        "<split>"
        "这一条特别长超过了六十个字，前半段先讲清楚今天为什么突然改了方案，避免大家待会对齐不上。"
        "后半段再补充一下明天的安排，上午十点准时开会，别忘了带上测试报告。"
    )
    segs5a = br._split_reply_segments(over60_two)
    check("5a 2 条中第 2 条超 60 字且有标点 → 再切一刀成 3 条，每条 ≤60 字",
          len(segs5a) == 3 and all(len(x) <= 60 for x in segs5a),
          [(len(x), x) for x in segs5a])

    over60_three = (
        "第一条。<split>第二条。<split>"
        + "这一条也很长超过六十个字而且中间有标点，但总条数已经达到三条上限所以不能再拆第四条。"
        + "后面的内容应该被六十宇上限自然截断而不是变成第四条。"
    )
    segs5b = br._split_reply_segments(over60_three)
    check("5b 已达 3 条上限 → 不扩成 4 条且每条 ≤60 字",
          len(segs5b) == 3 and all(len(x) <= 60 for x in segs5b),
          [(len(x), x) for x in segs5b])

    # ── 6) _CHAT_RULES 加强硬约束（动作规则移入两态开关） ──────────
    rules = br._CHAT_RULES
    check("6a _CHAT_RULES 含新增硬约束且保留原有规则与 _NO_ECHO 结尾（不含动作规则以免与开启态冲突）",
          "默认一句话，4~18 字；回答正经问题最多 2~3 句、80 字以内。" in rules
          and "禁止：下定义、辩论、排比与对仗、连续比喻、解释自己的设定、复述对方的话。" in rules
          and "不要写括号里的动作或表情" not in rules
          and "允许：只回两个字、反问、附和、跑题、直接不接。" in rules
          and "不用 Markdown" in rules and "文件路径" in rules
          and rules.rstrip().endswith(br._NO_ECHO),
          rules)

    # ── 7) msgs[0] 纯行为规则 ≤600 字 + 人格移入紧随 user 消息 + 事实独立 system ──
    reset()
    msgs_check = br._build_messages(BOT, "g" + GID, "小明", "在吗", search_hint=True)
    m0 = msgs_check[0]["content"]
    m1 = msgs_check[1]
    extra_sys_list = [m["content"] for m in msgs_check[2:] if m.get("role") == "system"]
    extra_sys_joined = "\n\n".join(extra_sys_list)
    check("7a msgs[0] 只留行为规则且长度 ≤600 字（不含人格、时间、召回、联网、动作开关）",
          msgs_check[0]["role"] == "system" and len(m0) <= 600
          and "你叫「阿青」" in m0 and m0.rstrip().endswith(br._NO_ECHO)
          and "你是阿青，说话随意简短。" not in m0
          and ("现在是 %s。" % br._now_text()) not in m0
          and "<recall>" not in m0 and "<search>" not in m0
          and "【动作与表情：" not in m0,
          "len=%d" % len(m0))
    check("7b 人格正文移到 msgs[1]（user）且带规定前缀",
          m1.get("role") == "user"
          and m1["content"].startswith(
              "【以下是这个角色的语料参考：只学语气与用词习惯，不要照抄其中的句子、比喻、设定；与上面的规则冲突时，一律以规则为准】"
          )
          and "你是阿青，说话随意简短。" in m1["content"],
          m1)
    check("7c 时间、动作开关、联网提示、召回提示均在独立 system 消息中",
          ("现在是 %s。" % br._now_text()) in extra_sys_joined
          and "【动作与表情：关闭】" in extra_sys_joined
          and "<search>" in extra_sys_joined
          and "<recall>" in extra_sys_joined,
          [x[:24] for x in extra_sys_list])

    # ── 8) 动作开关：配置优先级（单 bot > 全局 > 默认 false）+ 两态规则 + 关闭态剥离 ──
    act_file = os.path.join(BOT, "action.json")
    if os.path.exists(act_file):
        os.remove(act_file)
    reset()  # llm.json 缺省 action_enabled → False
    br._action_conf_cache.clear()
    check("8a 缺省默认 false（无 action.json、无 llm.action_enabled）",
          br._action_enabled(BOT, BASE) is False)

    write_llm(action_enabled=True)
    check("8b 全局 llm.json action_enabled=true → 生效为开",
          br._action_enabled(BOT, BASE) is True)

    with open(act_file, "w", encoding="utf-8") as f:
        json.dump({}, f)
    check("8c 单 bot action.json={}（字段缺失）→ 跟随全局（当前开）",
          br._action_enabled(BOT, BASE) is True)

    with open(act_file, "w", encoding="utf-8") as f:
        json.dump({"enabled": False}, f)
    check("8d 单 bot action.json enabled=false 覆盖全局 true → 生效为关",
          br._action_enabled(BOT, BASE) is False)

    write_llm(action_enabled=False)
    with open(act_file, "w", encoding="utf-8") as f:
        json.dump({"enabled": True}, f)
    check("8e 单 bot action.json enabled=true 覆盖全局 false → 生效为开",
          br._action_enabled(BOT, BASE) is True)

    # 8f: 两态规则注入 & 端到端关闭态剥离 / 开启态保留
    seen_on = []
    br._call_llm_sync = lambda conf, msgs, mt=400, tp=0.9: (
        seen_on.append(msgs) or "（歪头）今天（周三）见呀😊"
    )
    out_on = asyncio.run(br._reply(APPID, BOT, "g" + GID, "小明", "约几点"))
    sys_on = [m["content"] for m in seen_on[-1] if m.get("role") == "system"]
    check("8f 开启态：注入开启规则（非 msgs[0]），回复保留（歪头）与 emoji",
          "【动作与表情：开启】" not in sys_on[0]
          and any("【动作与表情：开启】" in s for s in sys_on[1:])
          and "（歪头）" in out_on and "😊" in out_on,
          out_on)

    os.remove(act_file)
    write_llm(action_enabled=False)
    seen_off = []
    br._call_llm_sync = lambda conf, msgs, mt=400, tp=0.9: (
        seen_off.append(msgs) or "（歪头）今天（周三）见呀*笑*😊"
    )
    out_off = asyncio.run(br._reply(APPID, BOT, "g" + GID, "小明", "约几点"))
    sys_off = [m["content"] for m in seen_off[-1] if m.get("role") == "system"]
    check("8g 关闭态：注入关闭规则（非 msgs[0]），本地兜底剥离括号动作/*动作*/emoji 且保留（周三）",
          "【动作与表情：关闭】" not in sys_off[0]
          and any("【动作与表情：关闭】" in s for s in sys_off[1:])
          and out_off == "今天（周三）见呀",
          out_off)

    shutil.rmtree(TMP, ignore_errors=True)
    ok = sum(1 for _n, c, _d in RESULTS if c)
    bad = [n for n, c, _d in RESULTS if not c]
    print("==== 像真人说话（六项改动）：%d/%d 通过 ====" % (ok, len(RESULTS)))
    if bad:
        print("失败：%s" % "，".join(bad))
    return 0 if ok == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
