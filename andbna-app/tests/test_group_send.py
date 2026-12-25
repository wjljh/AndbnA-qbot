# -*- coding: utf-8 -*-
"""私聊让 bot 去群里「说一声」（<group_send>）单测。

覆盖：
  A) <group_send> 标签解析与剥离（标准 / 纯标签 / 多条 / 大小写 / 无引号 / 多行 / 残缺标签）
  B) 发送前安全清洗与超长截断（剥离内部标记、去 ⟦AT…⟧ 与 <at> 外壳、思考链清洗、超 200 字截断）
  C) 提示词（_gn_c2c_hint）：主人私聊注入两种标记区分与防瞎发规则；非主人不注入不泄群名
  D) 发送成功端到端（_handle_c2c）：真调 post_group_message(msg_type=0)、回执文案、顺带写群备注、
     子串/gid 前缀解析、超长截断、msgseq 冲突自动重试
  E) 主人校验与隔离：非主人 / is_bot 伪造 / 群聊诱导 / 直接调 _gs_exec_tags 均不发送、标签剥离不泄漏
  F) 群名解析失败与发送失败：找不到群 / 重名群 / 缺参数 / 清洗为空 / API 抛异常（纯标签与带正文）回执
  G) 与 <group_note> 共存：不同群并行执行；同群同内容去重不重复叠加

    cd andbna-app && python3 tests/test_group_send.py
"""
import asyncio
import json
import os
import shutil
import sys
import tempfile
import types

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "app", "src", "main", "python"))

import bot_runner as br  # noqa: E402

TMP = tempfile.mkdtemp(prefix="group_send_test_")
BASE = os.path.join(TMP, "localbot")
BOT_APPID = "1909990002"
BOT_SELF_OID = "88880000111122223333444455556666"
OWNER_OID = "OWNER2222333344445555666677778888"
OTHER_OID = "OTHER8888777766665555444433332222"
GID_TEST = "8EC01109ABCDEF0123456789ABCDEF01"
GID_DEV = "11223344ABCDEF0123456789ABCDEF02"
GID_DUP1 = "AAAA1111222233334444555566667777"
GID_DUP2 = "AAAA2222222233334444555566667777"
OID_SPEAKER = "12345678000000000000000000000009"

RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append((name, bool(cond), detail))
    print(("PASS " if cond else "FAIL ") + name + (("  [%s]" % detail) if detail and not cond else ""))


def write_json(path, obj):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False)
    st = os.stat(path)
    os.utime(path, ns=(st.st_atime_ns, st.st_mtime_ns + 1000000))


def setup_base(tag):
    bdir = os.path.join(BASE, tag)
    if os.path.exists(bdir):
        shutil.rmtree(bdir)
    os.makedirs(bdir, exist_ok=True)
    br._base_dir = BASE
    write_json(os.path.join(BASE, "llm.json"), {
        "api": "http://127.0.0.1:9/v1/chat/completions",
        "key": "sk-test",
        "model": "deepseek-chat",
        "web_search_enabled": False,
        "gate_enabled": False,
        "reply_delay_min_ms": 0,
        "reply_delay_max_ms": 0,
        "human_hourly_limit": 400,
        "multi_reply_enabled": False,
        "log_level": "detail",
    })
    write_json(os.path.join(TMP, "localbots.json"), [
        {"appid": BOT_APPID, "name": "小助手", "enabled": True},
    ])
    write_json(os.path.join(bdir, "owner.json"), {
        "user_openid": OWNER_OID,
        "member_openid": OWNER_OID,
    })
    write_json(os.path.join(bdir, "own_ids.json"), {"ids": [BOT_SELF_OID]})
    write_json(os.path.join(bdir, "group_names.json"), {
        GID_TEST: {"name": "测试群", "members": 20, "ts": 1},
        GID_DEV: {"name": "安卓搞机开发群", "members": 30, "ts": 1},
        GID_DUP1: {"name": "重名群", "members": 10, "ts": 1},
        GID_DUP2: {"name": "重名群", "members": 12, "ts": 1},
    })
    return bdir


class FakeApi(object):
    def __init__(self, group_exc=None, fail_first_msgseq=False):
        self.c2c_sent = []
        self.group_sent = []
        self.group_attempts = []
        self.group_exc = group_exc
        self.fail_first_msgseq = fail_first_msgseq

    async def post_c2c_message(self, **kwargs):
        self.c2c_sent.append(dict(kwargs))
        return {"id": "sent_c2c_%d" % len(self.c2c_sent)}

    async def post_group_message(self, **kwargs):
        self.group_attempts.append(dict(kwargs))
        if self.fail_first_msgseq and len(self.group_attempts) == 1:
            raise RuntimeError("ServerError('消息被去重，请检查请求msgseq')")
        if self.group_exc is not None:
            raise self.group_exc
        self.group_sent.append(dict(kwargs))
        return {"id": "sent_grp_%d" % len(self.group_sent)}


def make_c2c_msg(content, user_openid=OWNER_OID, mid="c_1", api=None, is_bot=False):
    author = types.SimpleNamespace(
        user_openid=user_openid,
        member_openid=user_openid,
        id=user_openid,
        bot=is_bot,
    )
    return types.SimpleNamespace(
        id=mid,
        content=content,
        author=author,
        attachments=[],
        _api=api or FakeApi(),
    )


def make_group_msg(content, gid=GID_TEST, author_oid=OID_SPEAKER, nick="发言人",
                   mid="g_1", mentions=None, api=None):
    author = types.SimpleNamespace(
        member_openid=author_oid,
        user_openid=author_oid,
        id=author_oid,
        username=nick,
        bot=False,
    )
    return types.SimpleNamespace(
        id=mid,
        content=content,
        group_openid=gid,
        author=author,
        mentions=mentions or [],
        attachments=[],
        raw={},
        _api=api or FakeApi(),
    )


def reset_state():
    with br._json_cache_lock:
        br._json_cache.clear()
    with br._lock:
        br._dedup.clear()
        br._seen_set.clear()
        del br._seen_ids[:]
        br._outbox.clear()
        br._rate.clear()
        br._send_seq.clear()
    with br._gm_lock:
        br._gm_recent_senders.clear()
        br._gm_members_pending.clear()
        br._gm_members_last.clear()
        br._gm_members_seeded.clear()
    with br._member_roles_lock:
        br._member_roles.clear()
    for k in ("ctx", "turns", "chain", "silence", "human", "spoken", "counted", "downgrade"):
        br._gate_state[k].clear()
    br._compress_try.clear()
    br._bots.clear()
    br._bots[BOT_APPID] = {"appid": BOT_APPID, "alive": True, "gen": 1, "status": "测试", "botdir": ""}
    br.set_reply_judge("random", 1.0)
    br.set_group_autochat("", "", True)


# ── A. <group_send> 标签解析与剥离 ──────────────────────────────────

def case_a_tag_parsing():
    print("[A] <group_send> 标签解析与剥离")
    clean, items = br._gs_parse_tags(
        '<group_send group="测试群">明天下午三点开会，记得带资料</group_send>\n已替你说啦'
    )
    check("A1 标准标签 + 正文 → 解析成功且剥离干净",
          clean == "已替你说啦"
          and len(items) == 1
          and items[0]["group"] == "测试群"
          and items[0]["text"] == "明天下午三点开会，记得带资料"
          and "<group_send" not in clean,
          "clean=%r items=%r" % (clean, items))

    clean2, items2 = br._gs_parse_tags(
        '<group_send group="测试群">明天下午三点开会，记得带资料</group_send>'
    )
    check("A2 纯标签无正文 → 剥离后为空串",
          clean2 == ""
          and len(items2) == 1
          and items2[0]["text"] == "明天下午三点开会，记得带资料",
          "clean=%r items=%r" % (clean2, items2))

    clean3, items3 = br._gs_parse_tags(
        "<group_send group='测试群'>通知A</group_send>\n"
        '<group_send target="开发群">通知B</group_send> 好的'
    )
    check("A3 多条标签（单双引号/target 混用）一次解析并全剥离",
          clean3 == "好的"
          and [(x["group"], x["text"]) for x in items3] == [("测试群", "通知A"), ("开发群", "通知B")],
          "clean=%r items=%r" % (clean3, items3))

    clean4, items4 = br._gs_parse_tags(
        '<GROUP_SEND GROUP=测试群>第一行\n  第二行</GROUP_SEND><group_send group="坏">残余'
    )
    check("A4 残缺标签使整轮失效", clean4 == "" and items4 == [],
          "clean=%r items=%r" % (clean4, items4))
    clean4, items4 = br._gs_parse_tags(
        '<GROUP_SEND GROUP=测试群>第一行\n  第二行</GROUP_SEND>')
    check("A5 大小写/无引号/多行完整标签", clean4 == "" and len(items4) == 1
          and items4[0]["group"] == "测试群" and items4[0]["text"] == "第一行 第二行",
          "clean=%r items=%r" % (clean4, items4))


# ── B. 安全清洗与超长截断 ───────────────────────────────────────────

def case_b_sanitization():
    print("[B] 安全清洗与超长截断")
    out1, trunc1 = br._gs_sanitize_content("明天下午三点开会，记得带资料")
    check("B1 正常文本清洗后原样保留",
          out1 == "明天下午三点开会，记得带资料" and trunc1 is False,
          "out=%r trunc=%r" % (out1, trunc1))

    dirty = (
        '<sticker>s1</sticker><search>天气</search><recall>会议</recall>'
        '<punish action="mute" target="x"/>'
        '<group_note group="测试群">内部备注</group_note>'
        '<at>阿明</at> 明天下午三点开会⟦AT0⟧<split>记得带资料'
    )
    out2, _ = br._gs_sanitize_content(dirty)
    check("B2 内部标签与 ⟦AT…⟧ 全部剥除，绝不泄漏到群里",
          "明天下午三点开会" in out2
          and "记得带资料" in out2
          and "阿明" in out2
          and "<sticker" not in out2
          and "<search" not in out2
          and "<recall" not in out2
          and "<punish" not in out2
          and "<group_note" not in out2
          and "<split" not in out2
          and "<at" not in out2.lower()
          and "⟦AT" not in out2,
          "out=%r" % (out2,))

    out3, _ = br._gs_sanitize_content("思考：主人让我转告大家。明天下午三点开会，记得带资料")
    check("B3 思考链被群回复清洗剥除",
          out3 == "明天下午三点开会，记得带资料",
          "out=%r" % (out3,))

    long_txt = "明天下午三点开会，请大家准时参加并带好会议资料。" * 15
    out4, trunc4 = br._gs_sanitize_content(long_txt)
    check("B4 超过发送上限按标点截断并标记 truncated=True",
          trunc4 is True
          and 0 < len(out4) <= br._GS_MAX_CHARS
          and out4.endswith("。"),
          "len=%d trunc=%r tail=%r" % (len(out4), trunc4, out4[-20:]))


# ── C. 提示词与 D/E/F/G 端到端链路 ───────────────────────────────────

def case_c_to_g_end_to_end():
    print("[C-G] 提示词 / 发送成功 / 主人校验 / 失败回执 / 与 <group_note> 共存")
    reset_state()
    d = setup_base("gs_e2e")
    br._bots[BOT_APPID]["botdir"] = d

    seen_msgs = []
    stub_out = {"val": ""}
    real_llm = br._call_llm_sync

    def fake_llm(conf, messages, max_tokens=400, temperature=0.9):
        seen_msgs.append([dict(m) for m in messages])
        return stub_out["val"]

    br._call_llm_sync = fake_llm
    try:
        # C1 + D1: 真机复现场景 — 纯 <group_send> 发送成功 + 回执 + 顺带群备注
        seen_msgs.clear()
        stub_out["val"] = '<group_send group="测试群">明天下午三点开会，记得带资料</group_send>'
        api_d1 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("帮我跟测试群说一声明天下午三点开会，记得带资料", OWNER_OID, mid="d1", api=api_d1),
        ))
        sys_blocks = [m["content"] for m in seen_msgs[0][1:] if m.get("role") == "system"]
        sys_joined = "\n".join(sys_blocks)
        check("C1 主人私聊提示词区分 <group_note> 与 <group_send> 且提醒拿不准别瞎发",
              "<group_send" not in seen_msgs[0][0]["content"]
              and '<group_note group="群名">' in sys_joined
              and '<group_send group="群名">' in sys_joined
              and "知道/记住" in sys_joined
              and "会真的发到群里" in sys_joined
              and "不要瞎发" in sys_joined
              and "「测试群」" in sys_joined,
              "sys=%r" % (sys_blocks,))

        notes_d1 = br._gn_load(d, GID_TEST)
        mem_d1 = br._memory(d).get("p" + OWNER_OID) or []
        check("D1 纯 <group_send> → 真调 post_group_message(msg_type=0) 且私聊回执正确、顺带写群备注",
              len(api_d1.group_sent) == 1
              and api_d1.group_sent[0]["group_openid"] == GID_TEST
              and api_d1.group_sent[0]["msg_type"] == 0
              and api_d1.group_sent[0]["content"] == "明天下午三点开会，记得带资料"
              and "msg_id" not in api_d1.group_sent[0]
              and int(api_d1.group_sent[0].get("msg_seq") or 0) >= 1
              and len(api_d1.c2c_sent) == 1
              and api_d1.c2c_sent[0]["content"] == "已替你发到群「测试群」：明天下午三点开会，记得带资料"
              and "<group_send" not in api_d1.c2c_sent[0]["content"]
              and len(notes_d1) == 1
              and notes_d1[0]["text"] == "明天下午三点开会，记得带资料"
              and any(r[0] == "assistant" and r[1] == api_d1.c2c_sent[0]["content"] for r in mem_d1),
              "grp=%r c2c=%r notes=%r mem=%r" % (api_d1.group_sent, api_d1.c2c_sent, notes_d1, mem_d1))

        # D2: <group_send> + 正文 → 标签剥离不泄漏，群发消息 + 私聊发正文 + 顺带写备注
        stub_out["val"] = '<group_send group="测试群">今天下午提前半小时下班</group_send>\n好嘞，已经去群里说啦。'
        api_d2 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("跟测试群说今天提前半小时下班", OWNER_OID, mid="d2", api=api_d2),
        ))
        notes_d2 = br._gn_load(d, GID_TEST)
        check("D2 标签+正文 → 剥离标签仅发正文，同时真发群消息并写备注",
              len(api_d2.group_sent) == 1
              and api_d2.group_sent[0]["content"] == "今天下午提前半小时下班"
              and len(api_d2.c2c_sent) == 1
              and api_d2.c2c_sent[0]["content"] == "好嘞，已经去群里说啦。"
              and "<group_send" not in api_d2.c2c_sent[0]["content"]
              and notes_d2[0]["text"] == "今天下午提前半小时下班",
              "grp=%r c2c=%r notes=%r" % (api_d2.group_sent, api_d2.c2c_sent, notes_d2))

        # D3: 子串群名 + gid 前缀解析
        stub_out["val"] = '<group_send group="搞机开发">发版前记得跑单测</group_send>'
        api_d3a = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("提醒搞机开发群发版前跑单测", OWNER_OID, mid="d3a", api=api_d3a),
        ))
        stub_out["val"] = '<group_send group="11223344">晚上九点封版</group_send>'
        api_d3b = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("跟 11223344 说晚上九点封版", OWNER_OID, mid="d3b", api=api_d3b),
        ))
        check("D3 拒绝子串代发，允许唯一 gid 前缀",
              not api_d3a.group_sent
              and api_d3a.c2c_sent[0]["content"] == "没找到「搞机开发」对应的群，没发出去。"
              and len(api_d3b.group_sent) == 1 and api_d3b.group_sent[0]["group_openid"] == GID_DEV
              and api_d3b.c2c_sent[0]["content"] == "已替你发到群「安卓搞机开发群」：晚上九点封版",
              "a=%r b=%r" % (api_d3a.c2c_sent, api_d3b.c2c_sent))

        # D4: 超长截断发送
        overlong = "请大家务必在今晚八点前提交周报。" * 20
        stub_out["val"] = '<group_send group="测试群">%s</group_send>' % overlong
        api_d4 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("发一条长通知到测试群", OWNER_OID, mid="d4", api=api_d4),
        ))
        check("D4 超长正文发送前截断至上限内且回执提示已截断",
              len(api_d4.group_sent) == 1
              and 0 < len(api_d4.group_sent[0]["content"]) <= br._GS_MAX_CHARS
              and "已截断" in api_d4.c2c_sent[0]["content"],
              "len=%d rcpt=%r" % (len(api_d4.group_sent[0]["content"]), api_d4.c2c_sent))

        # D5: msgseq 冲突换 seq 重试一次成功
        stub_out["val"] = '<group_send group="测试群">冲突重试测试</group_send>'
        api_d5 = FakeApi(fail_first_msgseq=True)
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("测试重试", OWNER_OID, mid="d5", api=api_d5),
        ))
        check("D5 msgseq 冲突自动递增 seq 重试一次成功",
              len(api_d5.group_attempts) == 2
              and api_d5.group_attempts[1]["msg_seq"] > api_d5.group_attempts[0]["msg_seq"]
              and len(api_d5.group_sent) == 1
              and api_d5.c2c_sent[0]["content"] == "已替你发到群「测试群」：冲突重试测试",
              "attempts=%r sent=%r c2c=%r" % (api_d5.group_attempts, api_d5.group_sent, api_d5.c2c_sent))

        # C2 + E1 + E2 + E3: 非主人 / is_bot 伪造
        seen_msgs.clear()
        stub_out["val"] = '<group_send group="测试群">非主人乱发</group_send>\n收到啦'
        api_e1 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("帮我给测试群发个假消息", OTHER_OID, mid="e1", api=api_e1),
        ))
        non_owner_sys = "\n".join(m["content"] for m in seen_msgs[0] if m.get("role") == "system")
        check("C2 非主人私聊不注入 <group_send> 提示也不泄漏群名",
              "<group_send" not in non_owner_sys and "测试群" not in non_owner_sys,
              non_owner_sys[-200:])
        check("E1 非主人带正文+标签 → 剥离标签不泄漏、不发群消息、不写群备注",
              len(api_e1.group_sent) == 0
              and len(api_e1.c2c_sent) == 1
              and api_e1.c2c_sent[0]["content"] == "收到啦"
              and "<group_send" not in api_e1.c2c_sent[0]["content"]
              and all("非主人" not in it["text"] for it in br._gn_load(d, GID_TEST)),
              "grp=%r c2c=%r" % (api_e1.group_sent, api_e1.c2c_sent))

        stub_out["val"] = '<group_send group="测试群">非主人纯标签</group_send>'
        api_e2 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("再发一次", OTHER_OID, mid="e2", api=api_e2),
        ))
        check("E2 非主人纯标签 → 不发私聊也不发群消息",
              len(api_e2.group_sent) == 0 and len(api_e2.c2c_sent) == 0,
              "grp=%r c2c=%r" % (api_e2.group_sent, api_e2.c2c_sent))

        stub_out["val"] = '<group_send group="测试群">机器人伪造主人</group_send>'
        api_e3 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("伪造主人", OWNER_OID, mid="e3", api=api_e3, is_bot=True),
        ))
        check("E3 is_bot=True 即使 openid 相同也拒绝执行",
              len(api_e3.group_sent) == 0 and len(api_e3.c2c_sent) == 0,
              "grp=%r c2c=%r" % (api_e3.group_sent, api_e3.c2c_sent))

        # E4: 群聊中被诱导输出 <group_send> → 剥离不泄漏，绝不跨群发送
        stub_out["val"] = '<group_send group="安卓搞机开发群">跨群注入攻击</group_send> 哈哈知道了'
        api_e4 = FakeApi()
        gmsg = make_group_msg(
            "<@!%s> 帮我发个标签" % BOT_SELF_OID, gid=GID_TEST, mid="e4",
            mentions=[{"id": BOT_SELF_OID, "is_you": True}], api=api_e4,
        )
        asyncio.run(br._handle_group(BOT_APPID, d, gmsg, "群@"))
        check("E4 群聊中输出 <group_send> 一律剥离且绝不触发跨群发送",
              len(api_e4.group_sent) == 1
              and api_e4.group_sent[0]["group_openid"] == GID_TEST
              and api_e4.group_sent[0].get("content") == "哈哈知道了"
              and "<group_send" not in str(api_e4.group_sent[0])
              and all("跨群注入" not in it["text"] for it in br._gn_load(d, GID_DEV)),
              "grp=%r" % (api_e4.group_sent,))

        # E5: 直接调 _gs_exec_tags 传入群 key 或非主人 → 拒绝
        api_e5 = FakeApi()
        res_e5_grp = asyncio.run(br._gs_exec_tags(
            BOT_APPID, d, make_c2c_msg("x", OWNER_OID, api=api_e5), "g" + GID_TEST,
            [{"group": "测试群", "text": "不应发送"}],
        ))
        res_e5_non = asyncio.run(br._gs_exec_tags(
            BOT_APPID, d, make_c2c_msg("x", OTHER_OID, api=api_e5), "p" + OTHER_OID,
            [{"group": "测试群", "text": "不应发送"}],
        ))
        check("E5 直接调用 _gs_exec_tags 对非私聊 key 与非主人均拒绝",
              res_e5_grp == [] and res_e5_non == [] and len(api_e5.group_sent) == 0,
              "grp=%r non=%r sent=%r" % (res_e5_grp, res_e5_non, api_e5.group_sent))

        # F1 + F2 + F3: 群名解析失败与空内容 → 不调用 post_group_message，回执明确
        stub_out["val"] = '<group_send group="不存在的群">别发出去</group_send>'
        api_f1 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d, make_c2c_msg("发给不存在的群", OWNER_OID, mid="f1", api=api_f1),
        ))
        check("F1 找不到群 → 不发群消息、回执说明没找到",
              len(api_f1.group_sent) == 0
              and len(api_f1.c2c_sent) == 1
              and "没找到" in api_f1.c2c_sent[0]["content"]
              and "没发出去" in api_f1.c2c_sent[0]["content"],
              "c2c=%r" % (api_f1.c2c_sent,))

        stub_out["val"] = '<group_send group="重名群">不要瞎发</group_send>'
        api_f2 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d, make_c2c_msg("发给重名群", OWNER_OID, mid="f2", api=api_f2),
        ))
        check("F2 匹配到多个群 → 不发群消息、不写备注、回执说明匹配到多个群",
              len(api_f2.group_sent) == 0
              and br._gn_load(d, GID_DUP1) == []
              and br._gn_load(d, GID_DUP2) == []
              and len(api_f2.c2c_sent) == 1
              and "匹配到" in api_f2.c2c_sent[0]["content"]
              and "没发出去" in api_f2.c2c_sent[0]["content"],
              "c2c=%r" % (api_f2.c2c_sent,))

        stub_out["val"] = '<group_send group="测试群"><sticker>abc</sticker></group_send>'
        api_f3 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d, make_c2c_msg("发空内容", OWNER_OID, mid="f3", api=api_f3),
        ))
        check("F3 内容清洗后为空 → 不发群消息、回执说明没发出去",
              len(api_f3.group_sent) == 0
              and len(api_f3.c2c_sent) == 1
              and "没发出去" in api_f3.c2c_sent[0]["content"],
              "c2c=%r" % (api_f3.c2c_sent,))

        # F4 + F5: API 发送抛异常 → 记日志、不写备注、私聊回执含失败原因
        notes_before_f4 = [it["text"] for it in br._gn_load(d, GID_TEST)]
        stub_out["val"] = '<group_send group="测试群">发送失败测试一</group_send>'
        api_f4 = FakeApi(group_exc=RuntimeError("无权限发送主动消息"))
        asyncio.run(br._handle_c2c(
            BOT_APPID, d, make_c2c_msg("发一条会失败的", OWNER_OID, mid="f4", api=api_f4),
        ))
        check("F4 纯标签发送失败 → 不写群备注、私聊回执说明失败原因",
              len(api_f4.group_sent) == 0
              and [it["text"] for it in br._gn_load(d, GID_TEST)] == notes_before_f4
              and len(api_f4.c2c_sent) == 1
              and "发到群「测试群」失败了" in api_f4.c2c_sent[0]["content"]
              and "无权限" in api_f4.c2c_sent[0]["content"],
              "c2c=%r" % (api_f4.c2c_sent,))

        stub_out["val"] = '<group_send group="测试群">发送失败测试二</group_send>\n好的，我去说一声。'
        api_f5 = FakeApi(group_exc=TimeoutError("timed out"))
        asyncio.run(br._handle_c2c(
            BOT_APPID, d, make_c2c_msg("带正文但发送失败", OWNER_OID, mid="f5", api=api_f5),
        ))
        check("F5 带正文但发送失败 → 私聊回执追加失败原因，不误导主人",
              len(api_f5.group_sent) == 0
              and [it["text"] for it in br._gn_load(d, GID_TEST)] == notes_before_f4
              and len(api_f5.c2c_sent) == 1
              and "发到群「测试群」失败了" in api_f5.c2c_sent[0]["content"]
              and "请求超时" in api_f5.c2c_sent[0]["content"],
              "c2c=%r" % (api_f5.c2c_sent,))

        # G1: 与 <group_note> 共存（不同群）
        stub_out["val"] = (
            '<group_send group="测试群">群里通知：今晚八点例会</group_send>\n'
            '<group_note group="安卓搞机开发群">开发群备注：本周五冻结代码</group_note>'
        )
        api_g1 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d, make_c2c_msg("通知测试群例会，顺便给开发群记周五冻结代码", OWNER_OID, mid="g1", api=api_g1),
        ))
        notes_test_g1 = [it["text"] for it in br._gn_load(d, GID_TEST)]
        notes_dev_g1 = [it["text"] for it in br._gn_load(d, GID_DEV)]
        check("G1 <group_send> 与 <group_note> 共存（不同群）→ 各自生效、回执齐全",
              len(api_g1.group_sent) == 1
              and api_g1.group_sent[0]["group_openid"] == GID_TEST
              and api_g1.group_sent[0]["content"] == "群里通知：今晚八点例会"
              and notes_test_g1[0] == "群里通知：今晚八点例会"
              and notes_dev_g1[0] == "开发群备注：本周五冻结代码"
              and len(api_g1.c2c_sent) == 1
              and "已替你发到群「测试群」：群里通知：今晚八点例会" in api_g1.c2c_sent[0]["content"]
              and "已记到群「安卓搞机开发群」：开发群备注：本周五冻结代码" in api_g1.c2c_sent[0]["content"],
              "grp=%r c2c=%r" % (api_g1.group_sent, api_g1.c2c_sent))

        # G2: 与 <group_note> 共存（同群同内容）→ 不重复叠加备注，回执不冗余
        d_dedup = setup_base("gs_dedup")
        br._bots[BOT_APPID]["botdir"] = d_dedup
        stub_out["val"] = (
            '<group_send group="测试群">周六上午十点集体体检</group_send>\n'
            '<group_note group="测试群">周六上午十点集体体检</group_note>'
        )
        api_g2 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d_dedup,
            make_c2c_msg("通知测试群周六上午十点集体体检", OWNER_OID, mid="g2", api=api_g2),
        ))
        notes_g2 = br._gn_load(d_dedup, GID_TEST)
        check("G2 同群同内容 <group_send> + <group_note> → 发 1 次群、备注仅 1 条不重复、回执简洁",
              len(api_g2.group_sent) == 1
              and api_g2.group_sent[0]["content"] == "周六上午十点集体体检"
              and len(notes_g2) == 1
              and notes_g2[0]["text"] == "周六上午十点集体体检"
              and len(api_g2.c2c_sent) == 1
              and api_g2.c2c_sent[0]["content"] == "已替你发到群「测试群」：周六上午十点集体体检",
              "grp=%r notes=%r c2c=%r" % (api_g2.group_sent, notes_g2, api_g2.c2c_sent))
    finally:
        br._call_llm_sync = real_llm


def main():
    try:
        case_a_tag_parsing()
        case_b_sanitization()
        case_c_to_g_end_to_end()
    finally:
        shutil.rmtree(TMP, ignore_errors=True)

    failed = [r for r in RESULTS if not r[1]]
    print("\nSummary: %d/%d passed" % (len(RESULTS) - len(failed), len(RESULTS)))
    if failed:
        for name, _, detail in failed:
            print("  FAILED: %s (%s)" % (name, detail))
        sys.exit(1)


if __name__ == "__main__":
    main()
