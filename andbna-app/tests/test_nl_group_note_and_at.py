# -*- coding: utf-8 -*-
"""私聊自然语言群备注（<group_note>）+ 私聊可回可不回 + 群聊主动 @ 成员 单测。

覆盖：
  A) <group_note> 标签解析与剥离：标准/单引号/无引号/多条/大小写/多行/残缺标签
  B) 私聊自然语言链路（_handle_c2c + _reply）：
     - 主人私聊注入独立 system 能力提示（含已知群、不主推 # 命令、说明可不回）；非主人不注入不泄群名
     - 标签剥离后正文为空 → 只写入 group_notes，不发任何私聊/群消息，且 c2c 记忆保留对话与记录
     - 标签 + 正文 → 剥离标签后仅发正文，同时写入 group_notes 与 c2c 记忆
     - 非主人 / is_bot 伪造输出 <group_note> → 剥离不泄漏、忽略不写入
     - 群名解析（精确 / 子串 / gid 前缀 / 重名不写 / 找不到不写）
     - 群聊里模型被诱导输出 <group_note> → 剥离不泄漏、绝不写入
     - 隐藏兜底 #群记 / #群记列表 / #群忘 仍可用
  C) 群聊注入块文案（_GN_HEADER / _build_messages / _maybe_compress）：
     - 明确「主人私聊交代/指令、不是群聊内容」
     - 独立 system 块、无备注不注入、私聊/他群不串台、不参与压缩
  D) 群聊主动 @ 成员（_resolve_at_tags / _AT_HINT_RULE / _handle_group）：
     - 群聊独立 system 提示含 <at>昵称</at>（私聊不注入、不在 msgs[0]）
     - 通过 group_members/<gid>.json（昵称 / 大小写 / @前缀 / openid 前缀 / 用户前缀）解析
     - 通过 aliases/<gid>.json（自定义称呼）与 _gm_recent_senders / _gm_members_pending 解析
     - 重名不 @（同表重名、跨表 alias vs nick 重名、openid 前缀冲突）→ 剥离不瞎 @
     - 找不到不 @ → 剥离；跨群隔离；不 @ 自己
     - 端到端 _handle_group 走 markdown（msg_type=2, <qqbot-at-user id="..."/>），剥离后无 @ 退纯文本

    cd andbna-app && python3 tests/test_nl_group_note_and_at.py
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

TMP = tempfile.mkdtemp(prefix="nl_gn_at_test_")
BASE = os.path.join(TMP, "localbot")
BOT_APPID = "1909990001"
BOT_SELF_OID = "99990000111122223333444455556666"
OWNER_OID = "OWNER1111222233334444555566667777"
OTHER_OID = "OTHER9999888877776666555544443333"
GID_TEST = "8EC01109ABCDEF0123456789ABCDEF01"
GID_DEV = "11223344ABCDEF0123456789ABCDEF02"
GID_DUP1 = "AAAA1111222233334444555566667777"
GID_DUP2 = "AAAA2222222233334444555566667777"
GID_OTHER = "FFFF0000111122223333444455556666"

OID_MING = "AAAA1111000000000000000000000001"
OID_ALICE = "BBBB2222000000000000000000000002"
OID_DUP_A = "CCCC1111000000000000000000000003"
OID_DUP_B = "CCCC2222000000000000000000000004"
OID_BOSS_ALIAS = "DDDD1111000000000000000000000005"
OID_BOSS_NICK = "DDDD2222000000000000000000000006"
OID_RECENT = "EEEE1111000000000000000000000007"
OID_OTHER_GRP = "FFFF1111000000000000000000000008"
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
    def __init__(self):
        self.c2c_sent = []
        self.group_sent = []

    async def post_c2c_message(self, **kwargs):
        self.c2c_sent.append(dict(kwargs))
        return {"id": "sent_c2c_%d" % len(self.c2c_sent)}

    async def post_group_message(self, **kwargs):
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


# ── A. <group_note> 标签解析与剥离 ──────────────────────────────────

def case_a_tag_parsing():
    print("[A] <group_note> 标签解析与剥离")
    clean, items = br._gn_parse_tags(
        '<group_note group="测试群">明天下午三点开会，记得带资料</group_note>\n记下了'
    )
    check("A1 标准标签 + 正文 → 解析成功且剥离干净",
          clean == "记下了"
          and len(items) == 1
          and items[0]["group"] == "测试群"
          and items[0]["text"] == "明天下午三点开会，记得带资料"
          and "<group_note" not in clean,
          "clean=%r items=%r" % (clean, items))

    clean2, items2 = br._gn_parse_tags(
        '<group_note group="测试群">明天下午三点开会，记得带资料</group_note>'
    )
    check("A2 纯标签无正文 → 剥离后为空串",
          clean2 == "" and len(items2) == 1 and items2[0]["text"] == "明天下午三点开会，记得带资料",
          "clean=%r items=%r" % (clean2, items2))

    clean3, items3 = br._gn_parse_tags(
        "<group_note group='测试群'>通知A</group_note>\n"
        '<group_note group="开发群">通知B</group_note> 好的'
    )
    check("A3 多条标签（单双引号混用）一次解析并全剥离",
          clean3 == "好的"
          and [(x["group"], x["text"]) for x in items3] == [("测试群", "通知A"), ("开发群", "通知B")],
          "clean=%r items=%r" % (clean3, items3))

    clean4, items4 = br._gn_parse_tags(
        '<GROUP_NOTE GROUP=测试群>第一行\n  第二行</GROUP_NOTE><group_note group="坏">残余'
    )
    check("A4 残缺标签使整轮失效", clean4 == "" and items4 == [],
          "clean=%r items=%r" % (clean4, items4))
    clean4, items4 = br._gn_parse_tags(
        '<GROUP_NOTE GROUP=测试群>第一行\n  第二行</GROUP_NOTE>')
    check("A5 大小写/无引号/多行完整标签", clean4 == "" and len(items4) == 1
          and items4[0]["group"] == "测试群" and items4[0]["text"] == "第一行 第二行",
          "clean=%r items=%r" % (clean4, items4))


# ── B. 私聊自然语言写入 + 可回可不回 + 非主人忽略 + 群名解析 + 兜底 # 命令 ──

def case_b_c2c_natural_language():
    print("[B] 私聊自然语言写入、只执行不回、非主人忽略与 # 兜底")
    reset_state()
    d = setup_base("b_c2c_nl")
    br._bots[BOT_APPID]["botdir"] = d

    seen_msgs = []
    stub_out = {"val": ""}
    real_llm = br._call_llm_sync

    def fake_llm(conf, messages, max_tokens=400, temperature=0.9):
        seen_msgs.append([dict(m) for m in messages])
        return stub_out["val"]

    br._call_llm_sync = fake_llm
    try:
        # B1 + B3: 主人私聊自然说 + 模型只输出标签 → 写盘、不发私聊、不发群、进 c2c 记忆
        seen_msgs.clear()
        stub_out["val"] = '<group_note group="测试群">明天下午三点开会，记得带资料</group_note>'
        api1 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("帮我跟测试群说一句明天下午三点开会，记得带资料", OWNER_OID, mid="b1", api=api1),
        ))
        sys_blocks = [m["content"] for m in seen_msgs[0][1:] if m.get("role") == "system"]
        sys_joined = "\n".join(sys_blocks)
        check("B1 主人私聊注入独立 <group_note> 能力提示（非 msgs[0]、含已知群、要求回执、不推 # 命令）",
              len(seen_msgs) == 1
              and "<group_note" not in seen_msgs[0][0]["content"]
              and '<group_note group="群名">' in sys_joined
              and "记完一定要用一句话回主人" in sys_joined
              and "「测试群」" in sys_joined
              and "#群记" not in sys_joined,
              "sys=%r" % (sys_blocks,))

        notes_test = br._gn_load(d, GID_TEST)
        mem_c2c = br._memory(d).get("p" + OWNER_OID) or []
        check("B3 纯标签剥离后为空 → 写入 group_notes，并发一条私聊回执（不往群里发），c2c 记忆保留本次交代",
              len(api1.c2c_sent) == 1
              and "已记到群「测试群」" in api1.c2c_sent[0]["content"]
              and "明天下午三点开会" in api1.c2c_sent[0]["content"]
              and "<group_note" not in api1.c2c_sent[0]["content"]
              and len(api1.group_sent) == 0
              and len(notes_test) == 1
              and notes_test[0]["text"] == "明天下午三点开会，记得带资料"
              and any(r[0] == "user" and "明天下午三点开会" in r[1] for r in mem_c2c)
              and any(r[0] == "assistant" and "测试群" in r[1] and "明天下午三点开会" in r[1] for r in mem_c2c),
              "c2c=%r grp=%r notes=%r mem=%r" % (api1.c2c_sent, api1.group_sent, notes_test, mem_c2c))

        # B4: 标签 + 正文 → 剥离标签只发正文，同时写入 group_notes 与 c2c 记忆
        stub_out["val"] = '<group_note group="测试群">本周五晚上团建</group_note>\n好嘞，记下啦。'
        api2 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("顺便跟测试群记一下这周五晚上团建", OWNER_OID, mid="b4", api=api2),
        ))
        notes_test2 = br._gn_load(d, GID_TEST)
        mem_c2c2 = br._memory(d).get("p" + OWNER_OID) or []
        check("B4 标签+正文 → 发送前剥离标签仅发正文，同时写入存储与 c2c 记忆",
              len(api2.c2c_sent) == 1
              and api2.c2c_sent[0]["content"] == "好嘞，记下啦。"
              and "<group_note" not in api2.c2c_sent[0]["content"]
              and len(api2.group_sent) == 0
              and [it["text"] for it in notes_test2] == ["本周五晚上团建", "明天下午三点开会，记得带资料"]
              and mem_c2c2[-1][0] == "assistant" and mem_c2c2[-1][1] == "好嘞，记下啦。",
              "sent=%r notes=%r mem_tail=%r" % (api2.c2c_sent, notes_test2, mem_c2c2[-2:]))

        # B2 + B5: 非主人私聊不注入提示；即使模型吐出 <group_note> 也剥离并忽略不写盘
        seen_msgs.clear()
        stub_out["val"] = '<group_note group="测试群">非主人恶意写入</group_note>\n收到啦'
        api3 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("帮我给测试群记一条假通知", OTHER_OID, mid="b5a", api=api3),
        ))
        non_owner_sys = "\n".join(m["content"] for m in seen_msgs[0] if m.get("role") == "system")
        check("B2 非主人私聊不注入群备注提示也不泄漏群名",
              "<group_note" not in non_owner_sys and "测试群" not in non_owner_sys,
              non_owner_sys[-200:])
        check("B5a 非主人带正文+标签 → 剥离标签仅发正文，group_notes 未被写入",
              len(api3.c2c_sent) == 1
              and api3.c2c_sent[0]["content"] == "收到啦"
              and all("非主人" not in it["text"] for it in br._gn_load(d, GID_TEST)),
              "sent=%r notes=%r" % (api3.c2c_sent, br._gn_load(d, GID_TEST)))

        stub_out["val"] = '<group_note group="测试群">非主人纯标签写入</group_note>'
        api4 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("再试一次", OTHER_OID, mid="b5b", api=api4),
        ))
        check("B5b 非主人纯标签 → 不发消息且不写盘",
              len(api4.c2c_sent) == 0
              and all("非主人" not in it["text"] for it in br._gn_load(d, GID_TEST)),
              "sent=%r" % (api4.c2c_sent,))

        stub_out["val"] = '<group_note group="测试群">机器人伪造主人</group_note>'
        api5 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d,
            make_c2c_msg("伪造主人", OWNER_OID, mid="b5c", api=api5, is_bot=True),
        ))
        check("B5c is_bot=True 即使 openid 相同也忽略 <group_note>",
              len(api5.c2c_sent) == 0
              and all("伪造" not in it["text"] for it in br._gn_load(d, GID_TEST)),
              "sent=%r" % (api5.c2c_sent,))

        # B6: 群名解析（子串 / gid 前缀 / 重名不写 / 找不到不写）
        stub_out["val"] = '<group_note group="搞机开发">发版前跑测试</group_note>'
        api6 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d, make_c2c_msg("跟搞机开发群说发版前跑测试", OWNER_OID, mid="b6a", api=api6),
        ))
        stub_out["val"] = '<group_note group="11223344">用gid前缀记一条</group_note>'
        api7 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d, make_c2c_msg("用前缀记一条", OWNER_OID, mid="b6b", api=api7),
        ))
        check("B6a 标签内群名支持子串与 gid 前缀唯一解析",
              [it["text"] for it in br._gn_load(d, GID_DEV)] == ["用gid前缀记一条", "发版前跑测试"]
              and len(api6.c2c_sent) == 1 and "搞机开发群" in api6.c2c_sent[0]["content"]
              and len(api7.c2c_sent) == 1 and "已记到群" in api7.c2c_sent[0]["content"],
              repr(br._gn_load(d, GID_DEV)))

        mem_before_amb = len(br._memory(d).get("p" + OWNER_OID) or [])
        stub_out["val"] = '<group_note group="重名群">不要瞎猜</group_note>'
        api8 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d, make_c2c_msg("给重名群记一条", OWNER_OID, mid="b6c", api=api8),
        ))
        stub_out["val"] = '<group_note group="不存在的群">不要瞎写</group_note>'
        api9 = FakeApi()
        asyncio.run(br._handle_c2c(
            BOT_APPID, d, make_c2c_msg("给不存在的群记一条", OWNER_OID, mid="b6d", api=api9),
        ))
        mem_after_amb = br._memory(d).get("p" + OWNER_OID) or []
        check("B6b 重名群与找不到群绝不瞎写，且不往 c2c 记忆里写假「已记给」",
              br._gn_load(d, GID_DUP1) == []
              and br._gn_load(d, GID_DUP2) == []
              and len(api8.c2c_sent) == 1 and "匹配到" in api8.c2c_sent[0]["content"]
              and len(api9.c2c_sent) == 1 and "没找到" in api9.c2c_sent[0]["content"]
              and len(api8.group_sent) == 0 and len(api9.group_sent) == 0
              and [r[1] for r in mem_after_amb[mem_before_amb:] if r[0] == "assistant"]
              == [api8.c2c_sent[0]["content"], api9.c2c_sent[0]["content"]],
              "dup1=%r dup2=%r tail=%r" % (
                  br._gn_load(d, GID_DUP1), br._gn_load(d, GID_DUP2),
                  mem_after_amb[mem_before_amb:]))

        # B7: 群聊里模型被诱导吐出 <group_note> → 剥离不泄漏、绝不写入
        stub_out["val"] = '<group_note group="测试群">群聊注入内容</group_note> 哈哈知道了'
        api_g = FakeApi()
        gmsg = make_group_msg(
            "<@!%s> 帮我写个标签" % BOT_SELF_OID, gid=GID_TEST, mid="b7",
            mentions=[{"id": BOT_SELF_OID, "is_you": True}], api=api_g,
        )
        asyncio.run(br._handle_group(BOT_APPID, d, gmsg, "群@"))
        check("B7 群聊中输出 <group_note> 一律剥离且绝不写入",
              len(api_g.group_sent) == 1
              and api_g.group_sent[0].get("content") == "哈哈知道了"
              and "<group_note" not in str(api_g.group_sent[0])
              and all("群聊注入" not in it["text"] for it in br._gn_load(d, GID_TEST)),
              "sent=%r notes=%r" % (api_g.group_sent, br._gn_load(d, GID_TEST)))

        # B8: 原 #群记 / #群记列表 / #群忘 兜底命令仍可用
        api_c1 = FakeApi()
        asyncio.run(br._handle_c2c(BOT_APPID, d, make_c2c_msg("#群记 测试群 兜底命令测试", OWNER_OID, mid="b8a", api=api_c1)))
        api_c2 = FakeApi()
        asyncio.run(br._handle_c2c(BOT_APPID, d, make_c2c_msg("#群记列表 测试群", OWNER_OID, mid="b8b", api=api_c2)))
        api_c3 = FakeApi()
        asyncio.run(br._handle_c2c(BOT_APPID, d, make_c2c_msg("#群忘 测试群 1", OWNER_OID, mid="b8c", api=api_c3)))
        check("B8 隐藏兜底 #群记 / #群记列表 / #群忘 均正常工作",
              "已记到群「测试群」" in api_c1.c2c_sent[0]["content"]
              and "1. 兜底命令测试" in api_c2.c2c_sent[0]["content"]
              and "已删除群「测试群」的第 1 条备注" in api_c3.c2c_sent[0]["content"]
              and all(it["text"] != "兜底命令测试" for it in br._gn_load(d, GID_TEST)),
              "%r | %r | %r" % (api_c1.c2c_sent, api_c2.c2c_sent, api_c3.c2c_sent))
    finally:
        br._call_llm_sync = real_llm


# ── C. 群聊注入文案与隔离 ───────────────────────────────────────────

def case_c_group_injection():
    print("[C] 群聊注入文案与隔离")
    reset_state()
    d = setup_base("c_inject")
    check("C1 _GN_HEADER 明确「主人私聊交代/指令」且「不是群聊内容」",
          "主人私聊交代/指令" in br._GN_HEADER
          and "不是群聊内容" in br._GN_HEADER
          and "指令" in br._GN_HEADER,
          br._GN_HEADER)

    msgs_empty = br._build_messages(d, "g" + GID_TEST, "小明", "在吗")
    check("C2 无备注时不注入、不占位",
          not any(br._GN_HEADER in str(m.get("content") or "") for m in msgs_empty))

    br._gn_add(d, GID_TEST, "明天下午三点开会，记得带资料", by="owner", now=100)
    msgs_g = br._build_messages(d, "g" + GID_TEST, "小明", "明天几点开会？")
    gn_blocks = [m for m in msgs_g if m.get("role") == "system" and br._GN_HEADER in str(m.get("content") or "")]
    check("C3 有备注时作为独立 system 块注入，不在 msgs[0]",
          len(gn_blocks) == 1
          and msgs_g.index(gn_blocks[0]) > 0
          and br._GN_HEADER not in msgs_g[0]["content"]
          and gn_blocks[0]["content"] == br._GN_HEADER + "\n- 明天下午三点开会，记得带资料",
          repr(gn_blocks))

    msgs_p = br._build_messages(d, "p" + OWNER_OID, "", "你好")
    msgs_other = br._build_messages(d, "g" + GID_DEV, "小红", "你好")
    check("C4 私聊与其他群不注入本群备注",
          not any(br._GN_HEADER in str(m.get("content") or "") for m in msgs_p)
          and not any(br._GN_HEADER in str(m.get("content") or "") for m in msgs_other))


# ── D. 群聊主动 @ 成员 ─────────────────────────────────────────────

def case_d_proactive_at():
    print("[D] 群聊主动 @ 成员（成员表 / 称呼表 / 重名 / 找不到 / 端到端）")
    reset_state()
    d = setup_base("d_at")
    br._bots[BOT_APPID]["botdir"] = d

    # 准备本群成员表（group_members/<gid>.json）与自定义称呼表（aliases/<gid>.json）
    write_json(os.path.join(d, "group_members", GID_TEST + ".json"), {
        OID_MING.upper(): [OID_MING, "阿明", "member"],
        OID_ALICE.upper(): [OID_ALICE, "Alice", "member"],
        OID_DUP_A.upper(): [OID_DUP_A, "小明", "member"],
        OID_DUP_B.upper(): [OID_DUP_B, "小明", "member"],
        OID_BOSS_ALIAS.upper(): [OID_BOSS_ALIAS, "老王", "member"],
        OID_BOSS_NICK.upper(): [OID_BOSS_NICK, "老板", "member"],
        BOT_SELF_OID.upper(): [BOT_SELF_OID, "小助手", "member"],
    })
    write_json(os.path.join(d, "aliases", GID_TEST + ".json"), {
        OID_MING: "明哥",
        OID_BOSS_ALIAS: "老板",
    })
    # 他群成员（不能跨群命中）
    write_json(os.path.join(d, "group_members", GID_OTHER + ".json"), {
        OID_OTHER_GRP.upper(): [OID_OTHER_GRP, "外群人", "member"],
    })
    # 本群最近发言成员（尚未落盘）
    br._gm_note_recent_sender(GID_TEST, OID_RECENT, "小刚")

    # D1: 提示词检查
    msgs_g = br._build_messages(d, "g" + GID_TEST, "发言人", "提醒一下大家")
    msgs_p = br._build_messages(d, "p" + OWNER_OID, "", "你好")
    at_sys_g = [m["content"] for m in msgs_g[1:] if m.get("role") == "system" and "<at>昵称</at>" in m.get("content", "")]
    at_sys_p = [m["content"] for m in msgs_p if m.get("role") == "system" and "<at>昵称</at>" in m.get("content", "")]
    check("D1 群聊注入独立 <at> 提示（不在 msgs[0]），私聊不注入",
          len(at_sys_g) == 1
          and "<at>" not in msgs_g[0]["content"]
          and len(at_sys_p) == 0,
          "g=%r p=%r" % (at_sys_g, at_sys_p))

    # D2: group_members 昵称 / 大小写 / @前缀 / openid 前缀 / 用户前缀（当前 mentions 为空！）
    p1, ids1 = br._resolve_at_tags("<at>阿明</at> 明天三点开会", [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    p2, ids2 = br._resolve_at_tags("<at>alice</at> 记得带资料", [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    p3, ids3 = br._resolve_at_tags("<at>@阿明</at> 收到没", [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    p4, ids4 = br._resolve_at_tags("<at>AAAA1111</at> 看看群", [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    p5, ids5 = br._resolve_at_tags("<at>用户:BBBB2222</at> 来一下", [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    check("D2 无 mentions 时通过 group_members 解析昵称/大小写/@前缀/openid前缀/用户前缀",
          ids1 == [OID_MING] and br._at_markdown(p1, ids1) == '<qqbot-at-user id="%s"/> 明天三点开会' % OID_MING
          and ids2 == [OID_ALICE] and br._at_markdown(p2, ids2) == '<qqbot-at-user id="%s"/> 记得带资料' % OID_ALICE
          and ids3 == [OID_MING]
          and ids4 == [OID_MING]
          and ids5 == [OID_ALICE],
          "1=%r 2=%r 3=%r 4=%r 5=%r" % ((p1, ids1), (p2, ids2), (p3, ids3), (p4, ids4), (p5, ids5)))

    # D3: 自定义称呼表 aliases/<gid>.json
    pa, idsa = br._resolve_at_tags("<at>明哥</at> 开会啦", [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    check("D3 通过 aliases/<gid>.json 自定义称呼唯一命中同一成员",
          idsa == [OID_MING] and br._at_markdown(pa, idsa) == '<qqbot-at-user id="%s"/> 开会啦' % OID_MING,
          "pa=%r idsa=%r" % (pa, idsa))

    # D4: 最近发言成员 _gm_recent_senders
    pr, idsr = br._resolve_at_tags("<at>小刚</at> 别忘了", [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    check("D4 通过本群最近发言者表解析昵称",
          idsr == [OID_RECENT] and br._at_markdown(pr, idsr) == '<qqbot-at-user id="%s"/> 别忘了' % OID_RECENT,
          "pr=%r idsr=%r" % (pr, idsr))

    # D5: 重名不 @（同表重名、跨表 alias vs nick 重名、openid 前缀冲突）
    pd1, idsd1 = br._resolve_at_tags("<at>小明</at> 过来一下", [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    pd2, idsd2 = br._resolve_at_tags("<at>老板</at> 在吗", [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    pd3, idsd3 = br._resolve_at_tags("<at>CCCC</at> 喂", [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    check("D5 重名/跨表重名/前缀冲突一律剥离不 @",
          idsd1 == [] and pd1 == "过来一下" and "<at>" not in pd1
          and idsd2 == [] and pd2 == "在吗" and "<at>" not in pd2
          and idsd3 == [] and pd3 == "喂" and "<at>" not in pd3,
          "d1=%r d2=%r d3=%r" % ((pd1, idsd1), (pd2, idsd2), (pd3, idsd3)))

    # D6: 找不到不 @
    pn1, idsn1 = br._resolve_at_tags("<at>路人甲</at> 听说你来了", [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    pn2, idsn2 = br._resolve_at_tags("<at>根本不存在</at>", [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    check("D6 找不到成员一律剥离不 @（纯标签变空串）",
          idsn1 == [] and pn1 == "听说你来了" and idsn2 == [] and pn2 == "",
          "n1=%r n2=%r" % ((pn1, idsn1), (pn2, idsn2)))

    # D7: 跨群隔离 & 不 @ 自己
    po, idso = br._resolve_at_tags("<at>外群人</at> 你好", [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    ps, idss = br._resolve_at_tags("<at>小助手</at> 喊自己", [{"id": BOT_SELF_OID, "is_you": True, "username": "小助手"}],
                                   botdir=d, gid=GID_TEST, appid=BOT_APPID)
    check("D7 他群成员不跨群命中，且不 @ bot 自己",
          idso == [] and po == "你好" and idss == [] and ps == "喊自己",
          "o=%r s=%r" % ((po, idso), (ps, idss)))

    # D8: 同一条消息多个 <at>（可解析 + 重名混合）
    pm, idsm = br._resolve_at_tags("<at>阿明</at> 和 <at>小明</at> 和 <at>Alice</at> 都来",
                                   [], botdir=d, gid=GID_TEST, appid=BOT_APPID)
    mdm = br._at_markdown(pm, idsm)
    check("D8 多人 <at> 混杂重名 → 只 @ 唯一命中的两人，重名剥离",
          idsm == [OID_MING, OID_ALICE]
          and mdm == '<qqbot-at-user id="%s"/> 和 和 <qqbot-at-user id="%s"/> 都来' % (OID_MING, OID_ALICE),
          "ids=%r md=%r" % (idsm, mdm))

    # D9: 端到端 _handle_group 主动 @（群消息 mentions 里没有阿明，靠 group_members 走 markdown 发送）
    stub_out = {"val": "<at>阿明</at> 明天下午三点开会，记得带资料"}
    real_llm = br._call_llm_sync
    br._call_llm_sync = lambda conf, msgs, max_tokens=400, temperature=0.9: stub_out["val"]
    try:
        api_ok = FakeApi()
        msg_ok = make_group_msg(
            "<@!%s> 明天有什么安排？" % BOT_SELF_OID, gid=GID_TEST, mid="d9a",
            mentions=[{"id": BOT_SELF_OID, "is_you": True}], api=api_ok,
        )
        asyncio.run(br._handle_group(BOT_APPID, d, msg_ok, "群@"))
        check("D9a 端到端 _handle_group 主动 @ 本群成员走 markdown（msg_type=2）",
              len(api_ok.group_sent) == 1
              and api_ok.group_sent[0].get("msg_type") == 2
              and api_ok.group_sent[0].get("markdown") == {
                  "content": '<qqbot-at-user id="%s"/> 明天下午三点开会，记得带资料' % OID_MING
              },
              repr(api_ok.group_sent))

        stub_out["val"] = "<at>小明</at> 明天下午三点开会"
        api_dup = FakeApi()
        msg_dup = make_group_msg(
            "<@!%s> 提醒一下小明" % BOT_SELF_OID, gid=GID_TEST, mid="d9b",
            mentions=[{"id": BOT_SELF_OID, "is_you": True}], api=api_dup,
        )
        asyncio.run(br._handle_group(BOT_APPID, d, msg_dup, "群@"))
        check("D9b 端到端 _handle_group 重名剥离后退纯文本（msg_type=0）不瞎 @",
              len(api_dup.group_sent) == 1
              and api_dup.group_sent[0].get("msg_type") == 0
              and api_dup.group_sent[0].get("content") == "明天下午三点开会"
              and api_dup.group_sent[0].get("markdown") is None,
              repr(api_dup.group_sent))
    finally:
        br._call_llm_sync = real_llm


def main():
    try:
        case_a_tag_parsing()
        case_b_c2c_natural_language()
        case_c_group_injection()
        case_d_proactive_at()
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
