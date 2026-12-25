# -*- coding: utf-8 -*-
"""私聊群备注（#群记 / #群记列表 / #群忘）与群聊上下文注入单测。

覆盖：
  A) 存储与增删查改：<botdir>/group_notes/<gid>.json 格式、走 _save_json、不碰 memory.json、
     去重置顶、30 条上限、单条 200 字截断、按序号/全部删除、非法 gid 防穿越
  B) 群名解析：唯一群名、唯一子串、精确优先于子串、重名反问、gid 前缀（含未命名群与重前缀）、
     找不到、跨 bot 隔离、不把 c2c 会话当群
  C) 私聊入口（_handle_c2c）：主人三条命令回执、带空格群名、缺参用法、非主人拒绝（不写盘/不泄群名/不走模型）、
     不向群发消息、普通消息与相似前缀不误拦
  D) 上下文注入（_build_messages）：有备注时作为独立 system 块注入、无备注不占位、
     总长度 ≤ 800 字截断、私聊与他群不串台
  E) 上下文压缩隔离（_maybe_compress）：摘要 prompt 不含群备注、压缩后备注文件不变、
     压缩后 _build_messages 仍完整注入群备注

    cd andbna-app && python3 tests/test_group_notes.py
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

BASE = tempfile.mkdtemp(prefix="gn_test_")
BOT_A = "gn_bot_A"
BOT_B = "gn_bot_B"
OWNER_OID = "OWNER1111222233334444555566667777"
OTHER_OID = "OTHER9999888877776666555544443333"
GID_1 = "8EC01109ABCDEF0123456789ABCDEF01"
GID_2 = "AAAA2222333344445555666677778888"
GID_3 = "AAAA9999333344445555666677778888"
GID_4 = "BBBB1111222233334444555566667777"
GID_B_ONLY = "CCCC0000111122223333444455556666"
RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append((name, bool(cond), detail))
    print(("PASS " if cond else "FAIL ") + name + (("  [%s]" % detail) if detail and not cond else ""))


def mkbot(tag):
    d = os.path.join(BASE, tag)
    if os.path.exists(d):
        shutil.rmtree(d)
    os.makedirs(d, exist_ok=True)
    return d


def write_json(path, obj):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False)
    st = os.stat(path)
    os.utime(path, ns=(st.st_atime_ns, st.st_mtime_ns + 1000000))


def write_owner(botdir, oid=OWNER_OID):
    write_json(os.path.join(botdir, "owner.json"), {
        "member_openid": oid,
        "user_openid": oid,
    })


def write_groups(botdir, group_names=None, known_chats=None):
    if group_names is not None:
        write_json(os.path.join(botdir, "group_names.json"), group_names)
    if known_chats is not None:
        write_json(os.path.join(botdir, "known_chats.json"), {"chats": known_chats})


class FakeApi(object):
    def __init__(self):
        self.c2c_sent = []
        self.group_sent = []

    async def post_c2c_message(self, **kwargs):
        self.c2c_sent.append(kwargs)
        return {"id": "sent_c2c_%d" % len(self.c2c_sent)}

    async def post_group_message(self, **kwargs):
        self.group_sent.append(kwargs)
        return {"id": "sent_grp_%d" % len(self.group_sent)}


def make_c2c_msg(content, user_openid=OWNER_OID, mid="m_1", api=None, is_bot=False):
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


def reset_state():
    with br._json_cache_lock:
        br._json_cache.clear()
    with br._lock:
        br._dedup.clear()
    br._compress_try.clear()


# ── A. 存储、增/去重/上限/截断/删/路径防护 ───────────────────────

def case_storage_and_crud():
    reset_state()
    d = mkbot("a_storage")

    # 1) 验证写盘确实走 _save_json 且不碰 memory.json
    saved_paths = []
    real_save = br._save_json

    def spy_save(path, obj, compact=False, cache_obj=False):
        saved_paths.append(path)
        return real_save(path, obj, compact=compact, cache_obj=cache_obj)

    br._save_json = spy_save
    try:
        r1 = br._gn_add(d, GID_1, "群主叫阿明", now=1700000001)
        r2 = br._gn_add(d, GID_1, "每周五晚 8 点开黑", now=1700000002)
    finally:
        br._save_json = real_save

    note_path = os.path.join(d, "group_notes", GID_1 + ".json")
    mem_path = os.path.join(d, "memory.json")
    with open(note_path, "r", encoding="utf-8") as f:
        disk = json.load(f)

    check("A1 存储路径 <botdir>/group_notes/<gid>.json 正确且走 _save_json",
          os.path.isfile(note_path) and note_path in saved_paths and not os.path.exists(mem_path),
          "saved=%r mem=%s" % (saved_paths, os.path.exists(mem_path)))

    check("A2 JSON 格式为 {items:[{text,ts,by}]} 且最新置顶",
          r1["ok"] and r2["ok"] and r2["count"] == 2
          and isinstance(disk.get("items"), list) and len(disk["items"]) == 2
          and disk["items"][0] == {"text": "每周五晚 8 点开黑", "ts": 1700000002, "by": "owner"}
          and disk["items"][1] == {"text": "群主叫阿明", "ts": 1700000001, "by": "owner"},
          repr(disk))

    # 2) 同内容去重：更新时间戳并置顶，不新增
    r_dup = br._gn_add(d, GID_1, "群主叫阿明", now=1700000099)
    items = br._gn_load(d, GID_1)
    check("A3 同内容去重：不新增、更新时间并置顶到第 1 条",
          r_dup["ok"] and r_dup["status"] == "updated" and r_dup["count"] == 2
          and len(items) == 2
          and items[0]["text"] == "群主叫阿明" and items[0]["ts"] == 1700000099
          and items[1]["text"] == "每周五晚 8 点开黑",
          repr(items))

    # 3) 单条超过 200 字截断
    long_txt = "测" * 250
    r_long = br._gn_add(d, GID_1, long_txt, now=1700000100)
    items = br._gn_load(d, GID_1)
    check("A4 单条超过 200 字截断至 200 字并标记 truncated=True",
          r_long["ok"] and r_long["truncated"] is True
          and len(r_long["text"]) == 200 and len(items[0]["text"]) == 200,
          "len=%d trunc=%s" % (len(r_long["text"]), r_long["truncated"]))

    # 4) 每群最多 30 条上限（第 31 条挤掉最早的）
    d_cap = mkbot("a_cap")
    for i in range(1, 31):
        res = br._gn_add(d_cap, GID_1, "备注-%02d" % i, now=1700001000 + i)
        assert res["ok"] and res["evicted"] == 0
    r31 = br._gn_add(d_cap, GID_1, "备注-31", now=1700002000)
    items_cap = br._gn_load(d_cap, GID_1)
    texts_cap = [it["text"] for it in items_cap]
    check("A5 超过 30 条上限：总数保持 30、新条置顶、最早条被挤出",
          r31["ok"] and r31["count"] == 30 and r31["evicted"] == 1
          and len(items_cap) == 30 and texts_cap[0] == "备注-31"
          and "备注-01" not in texts_cap and "备注-02" in texts_cap,
          "count=%d head=%s tail=%s" % (len(items_cap), texts_cap[0], texts_cap[-1]))

    # 满 30 条时去重已有条目不挤掉别的条目
    r31_dup = br._gn_add(d_cap, GID_1, "备注-02", now=1700002050)
    items_cap2 = br._gn_load(d_cap, GID_1)
    check("A6 满 30 条时同内容去重置顶不挤掉其他条目",
          r31_dup["ok"] and r31_dup["status"] == "updated"
          and r31_dup["evicted"] == 0 and len(items_cap2) == 30
          and items_cap2[0]["text"] == "备注-02",
          "head=%s count=%d" % (items_cap2[0]["text"], len(items_cap2)))

    # 5) 删除：按序号 / 越界 / 全部 / 空群
    d_del = mkbot("a_del")
    br._gn_add(d_del, GID_1, "第一条", now=10)
    br._gn_add(d_del, GID_1, "第二条", now=20)
    br._gn_add(d_del, GID_1, "第三条", now=30)
    # 顺序为：1.第三条  2.第二条  3.第一条
    bad1 = br._gn_delete(d_del, GID_1, "0")
    bad2 = br._gn_delete(d_del, GID_1, "99")
    bad3 = br._gn_delete(d_del, GID_1, "abc")
    ok_one = br._gn_delete(d_del, GID_1, "2")
    after_one = [it["text"] for it in br._gn_load(d_del, GID_1)]
    ok_all = br._gn_delete(d_del, GID_1, "全部")
    after_all = br._gn_load(d_del, GID_1)
    empty_del = br._gn_delete(d_del, GID_1, "1")
    check("A7 删除：越界/非数字拒绝，按序号删对条目，全部清空，空群返回 empty",
          bad1["status"] == "bad_index" and bad2["status"] == "bad_index" and bad3["status"] == "bad_index"
          and ok_one["ok"] and ok_one["removed"] == "第二条" and after_one == ["第三条", "第一条"]
          and ok_all["ok"] and ok_all["status"] == "cleared" and ok_all["removed_count"] == 2
          and after_all == [] and empty_del["status"] == "empty",
          "after_one=%r ok_all=%r" % (after_one, ok_all))

    # 6) 路径穿越防护
    check("A8 非法 gid（含路径分隔符或 ..）被拦截",
          br._gn_path(d, "../evil") == "" and br._gn_path(d, "a/b") == "" and br._gn_path(d, "..") == "")


# ── B. 群名解析（唯一 / 重名 / 找不到 / gid 前缀 / 跨 bot 隔离）────

def case_group_resolution():
    reset_state()
    d_a = mkbot("b_bot_a")
    d_b = mkbot("b_bot_b")

    write_groups(
        d_a,
        group_names={
            GID_1: {"name": "安卓搞机交流群", "members": 50, "ts": 1},
            GID_2: {"name": "摸鱼群", "members": 20, "ts": 1},
            GID_3: {"name": "摸鱼群", "members": 18, "ts": 1},
        },
        known_chats=[
            {"openid": OWNER_OID, "kind": "c2c", "name": "主人私聊"},
            {"openid": GID_4, "kind": "group"},  # 未命名群，仅 known_chats 有记录
            {"openid": "DDDD1111222233334444555566667777", "kind": "group", "name": "测试群"},
            {"openid": "DDDD2222222233334444555566667777", "kind": "group", "name": "测试群2"},
        ],
    )
    write_groups(
        d_b,
        group_names={GID_B_ONLY: {"name": "仅B可见的群", "members": 10, "ts": 1}},
        known_chats=[{"openid": GID_B_ONLY, "kind": "group", "name": "仅B可见的群"}],
    )

    st, grp, _ = br._gn_resolve_group(d_a, "安卓搞机交流群")
    check("B1 精确群名唯一命中", st == "ok" and grp["gid"] == GID_1, "%s %r" % (st, grp))

    st, grp, _ = br._gn_resolve_group(d_a, "搞机交流")
    check("B2 唯一子串命中", st == "ok" and grp["gid"] == GID_1, "%s %r" % (st, grp))

    st, grp, hits = br._gn_resolve_group(d_a, "测试群")
    check("B3 精确群名与子串命中不同群时拒绝猜测",
          st == "ambiguous" and grp is None and {g["name"] for g in hits} == {"测试群", "测试群2"}, "%s %r" % (st, grp))

    st, grp, cands = br._gn_resolve_group(d_a, "摸鱼群")
    check("B4 重名群返回 ambiguous 并列出两个候选，绝不瞎猜",
          st == "ambiguous" and grp is None and len(cands) == 2
          and {c["gid"] for c in cands} == {GID_2, GID_3},
          "%s %r" % (st, cands))

    st, grp, _ = br._gn_resolve_group(d_a, "8EC01109")
    check("B5 gid 8位前缀唯一命中", st == "ok" and grp["gid"] == GID_1, "%s %r" % (st, grp))

    st, grp, _ = br._gn_resolve_group(d_a, "bbbb1111")
    check("B6 未命名群（仅 known_chats）通过 gid 前缀（大小写不敏感）命中",
          st == "ok" and grp["gid"] == GID_4, "%s %r" % (st, grp))

    st, grp, cands = br._gn_resolve_group(d_a, "AAAA")
    check("B7 多个群共享同一 gid 前缀返回 ambiguous",
          st == "ambiguous" and grp is None and {c["gid"] for c in cands} == {GID_2, GID_3},
          "%s %r" % (st, cands))

    st, grp, cands = br._gn_resolve_group(d_a, "AAAA2222")
    check("B8 更长 gid 前缀可消歧重名群",
          st == "ok" and grp["gid"] == GID_2, "%s %r" % (st, grp))

    st, grp, _ = br._gn_resolve_group(d_a, "不存在的神秘群")
    check("B9 找不到返回 not_found", st == "not_found" and grp is None, "%s" % st)

    st, grp, _ = br._gn_resolve_group(d_a, "仅B可见的群")
    st2, grp2, _ = br._gn_resolve_group(d_a, "CCCC0000")
    check("B10 跨 bot 隔离：Bot A 查不到 Bot B 的群（群名与 gid 均不行）",
          st == "not_found" and st2 == "not_found", "%s %s" % (st, st2))

    st, grp, _ = br._gn_resolve_group(d_a, OWNER_OID[:8])
    st_nm, _, _ = br._gn_resolve_group(d_a, "主人私聊")
    check("B11 known_chats 里的 c2c 会话绝不当作群",
          st == "not_found" and st_nm == "not_found", "%s %s" % (st, st_nm))


# ── C. 私聊入口 _handle_c2c：三条命令 + 非主人拒绝 + 不发群 ────────

def case_c2c_commands():
    reset_state()
    d = mkbot("c_c2c")
    write_owner(d, OWNER_OID)
    write_groups(
        d,
        group_names={
            GID_1: {"name": "安卓搞机", "members": 99, "ts": 1},
            GID_2: {"name": "重名群", "members": 10, "ts": 1},
            GID_3: {"name": "重名群", "members": 12, "ts": 1},
            GID_4: {"name": "Android Dev", "members": 8, "ts": 1},
        },
    )

    reply_called = []
    real_reply = br._reply

    async def fake_reply(*args, **kwargs):
        reply_called.append((args, kwargs))
        return "普通私聊回复"

    br._reply = fake_reply
    try:
        # 1) 非主人发三条命令全部被拒，不写盘、不泄漏群名、不走 _reply、不发群
        for idx, cmd_txt in enumerate((
            "#群记 安卓搞机 试图篡改",
            "#群记列表 安卓搞机",
            "#群忘 安卓搞机 1",
            "#群记列表 不存在的群",
        ), 1):
            api = FakeApi()
            msg = make_c2c_msg(cmd_txt, user_openid=OTHER_OID, mid="non_owner_%d" % idx, api=api)
            asyncio.run(br._handle_c2c(BOT_A, d, msg))
            sent_txt = api.c2c_sent[0]["content"] if api.c2c_sent else ""
            check("C1.%d 非主人执行 %s 被短拒绝且不漏群信息" % (idx, cmd_txt.split()[0]),
                  len(api.c2c_sent) == 1 and sent_txt == br._GN_NOT_OWNER_REPLY
                  and "安卓搞机" not in sent_txt and len(api.group_sent) == 0,
                  "sent=%r" % (api.c2c_sent,))

        check("C1.5 非主人发命令后未写入备注文件且未调 _reply",
              br._gn_load(d, GID_1) == [] and len(reply_called) == 0,
              "notes=%r reply=%d" % (br._gn_load(d, GID_1), len(reply_called)))

        # bot 作者伪造 owner openid 同样拒绝
        api_bot = FakeApi()
        msg_bot = make_c2c_msg("#群记 安卓搞机 机器人冒充", user_openid=OWNER_OID,
                               mid="bot_spoof", api=api_bot, is_bot=True)
        asyncio.run(br._handle_c2c(BOT_A, d, msg_bot))
        check("C1.6 is_bot=True 即使 openid 相同也拒绝",
              len(api_bot.c2c_sent) == 1 and api_bot.c2c_sent[0]["content"] == br._GN_NOT_OWNER_REPLY
              and br._gn_load(d, GID_1) == [],
              repr(api_bot.c2c_sent))

        # 2) 主人 #群记 新增
        api = FakeApi()
        asyncio.run(br._handle_c2c(BOT_A, d, make_c2c_msg("#群记 安卓搞机 群里禁止发广告链接", mid="c2", api=api)))
        r_add1 = api.c2c_sent[0]["content"]
        check("C2 主人 #群记 新增回执含群名与条数，且绝不发群",
              "群「安卓搞机」" in r_add1 and "共 1 条" in r_add1 and len(api.group_sent) == 0,
              repr(r_add1))

        # 主人 #群记 超 200 字截断回执
        api = FakeApi()
        asyncio.run(br._handle_c2c(BOT_A, d, make_c2c_msg("#群记 安卓搞机 " + "长" * 220, mid="c3", api=api)))
        r_trunc = api.c2c_sent[0]["content"]
        check("C3 主人 #群记 超 200 字回执含截断提示",
              "截断" in r_trunc and "200" in r_trunc and "共 2 条" in r_trunc,
              repr(r_trunc))

        # 主人 #群记 同内容去重置顶回执
        api = FakeApi()
        asyncio.run(br._handle_c2c(BOT_A, d, make_c2c_msg("#群记 安卓搞机 群里禁止发广告链接", mid="c4", api=api)))
        r_dedup = api.c2c_sent[0]["content"]
        check("C4 主人 #群记 同内容去重置顶回执",
              "已有相同备注" in r_dedup and "置顶" in r_dedup and "共 2 条" in r_dedup,
              repr(r_dedup))

        # 主人 #群记列表
        api = FakeApi()
        asyncio.run(br._handle_c2c(BOT_A, d, make_c2c_msg("#群记列表 安卓搞机", mid="c5", api=api)))
        r_list = api.c2c_sent[0]["content"]
        check("C5 主人 #群记列表 带序号列出",
              "群「安卓搞机」" in r_list and "1. 群里禁止发广告链接" in r_list and "\n2. " in r_list,
              repr(r_list))

        # 主人用 gid 前缀操作 + #群忘 按序号删除
        api = FakeApi()
        asyncio.run(br._handle_c2c(BOT_A, d, make_c2c_msg("#群忘 8EC01109 2", mid="c6", api=api)))
        r_del1 = api.c2c_sent[0]["content"]
        check("C6 主人用 gid 前缀执行 #群忘 序号删除",
              "已删除群「安卓搞机」的第 2 条备注" in r_del1 and "还剩 1 条" in r_del1
              and len(br._gn_load(d, GID_1)) == 1,
              repr(r_del1))

        # 主人 #群忘 全部
        api = FakeApi()
        asyncio.run(br._handle_c2c(BOT_A, d, make_c2c_msg("#群忘 安卓搞机 全部", mid="c7", api=api)))
        r_del_all = api.c2c_sent[0]["content"]
        check("C7 主人 #群忘 全部清空",
              "已清空群「安卓搞机」的全部 1 条备注" in r_del_all and br._gn_load(d, GID_1) == [],
              repr(r_del_all))

        # 空群 #群记列表
        api = FakeApi()
        asyncio.run(br._handle_c2c(BOT_A, d, make_c2c_msg("#群记列表 安卓搞机", mid="c8", api=api)))
        check("C8 空群 #群记列表 提示无备注",
              "目前没有备注" in api.c2c_sent[0]["content"], repr(api.c2c_sent[0]["content"]))

        # 重名反问 + 找不到反问
        api_amb = FakeApi()
        asyncio.run(br._handle_c2c(BOT_A, d, make_c2c_msg("#群记 重名群 测试内容", mid="c9", api=api_amb)))
        r_amb = api_amb.c2c_sent[0]["content"]
        check("C9 重名群回执反问（列 gid 前缀，且不写入任一群）",
              "匹配到多个群" in r_amb and GID_2[:8] in r_amb and GID_3[:8] in r_amb
              and br._gn_load(d, GID_2) == [] and br._gn_load(d, GID_3) == [],
              repr(r_amb))

        api_nf = FakeApi()
        asyncio.run(br._handle_c2c(BOT_A, d, make_c2c_msg("#群记 根本没有这个群 123", mid="c10", api=api_nf)))
        r_nf = api_nf.c2c_sent[0]["content"]
        check("C10 找不到群回执反问并列出已知群",
              "没找到" in r_nf and "安卓搞机" in r_nf, repr(r_nf))

        # 带空格群名支持（引号 + #群忘 rsplit）
        api_sp1 = FakeApi()
        asyncio.run(br._handle_c2c(BOT_A, d, make_c2c_msg('#群记 "Android Dev" 发版前跑全量单测', mid="c11", api=api_sp1)))
        api_sp2 = FakeApi()
        asyncio.run(br._handle_c2c(BOT_A, d, make_c2c_msg("#群忘 Android Dev 1", mid="c12", api=api_sp2)))
        check("C11 带空格群名支持引号写入与 #群忘 删除",
              "群「Android Dev」" in api_sp1.c2c_sent[0]["content"]
              and "已删除群「Android Dev」的第 1 条备注" in api_sp2.c2c_sent[0]["content"]
              and br._gn_load(d, GID_4) == [],
              "%r | %r" % (api_sp1.c2c_sent, api_sp2.c2c_sent))

        # 缺参用法提示 & 全角 ＃
        api_u = FakeApi()
        asyncio.run(br._handle_c2c(BOT_A, d, make_c2c_msg("＃群记", mid="c13", api=api_u)))
        check("C12 全角 ＃ 与缺参给出用法提示",
              "用法：#群记" in api_u.c2c_sent[0]["content"], repr(api_u.c2c_sent[0]["content"]))

        # 普通聊天 / 相似前缀「#群记录」不误拦，照常进入 _reply
        api_norm = FakeApi()
        asyncio.run(br._handle_c2c(BOT_A, d, make_c2c_msg("#群记录 今天聊了什么", mid="c14", api=api_norm)))
        check("C13 相似前缀 #群记录 不误拦，交给正常 _reply",
              len(reply_called) == 1 and api_norm.c2c_sent[0]["content"] == "普通私聊回复",
              "reply=%d sent=%r" % (len(reply_called), api_norm.c2c_sent))
    finally:
        br._reply = real_reply


# ── D. 上下文注入（_build_messages）──────────────────────────────

def case_context_injection():
    reset_state()
    d = mkbot("d_inject")
    key_g1 = "g" + GID_1
    key_g2 = "g" + GID_2
    key_p = "p" + OWNER_OID

    # 1) 无备注时不注入、不占位
    msgs_empty = br._build_messages(d, key_g1, "小明", "大家好")
    has_hdr_empty = any(br._GN_HEADER in str(m.get("content") or "") for m in msgs_empty)
    check("D1 无备注时不注入、不占位", not has_hdr_empty, "msgs=%d" % len(msgs_empty))

    # 2) 有备注时作为独立 system 块注入（不在 msgs[0] 里，也不在 user 里）
    br._gn_add(d, GID_1, "群主叫阿明", now=100)
    br._gn_add(d, GID_1, "周五晚上 8 点打副本", now=200)
    msgs_g1 = br._build_messages(d, key_g1, "小明", "什么时候打副本？")

    note_msgs = [m for m in msgs_g1 if br._GN_HEADER in str(m.get("content") or "")]
    check("D2 有备注时注入为独立 system 块，格式精确且不在 msgs[0]",
          len(note_msgs) == 1
          and note_msgs[0]["role"] == "system"
          and msgs_g1.index(note_msgs[0]) > 0
          and br._GN_HEADER not in str(msgs_g1[0].get("content") or "")
          and note_msgs[0]["content"] == (
              br._GN_HEADER + "\n- 周五晚上 8 点打副本\n- 群主叫阿明"
          ),
          repr(note_msgs))

    # 3) 私聊与他群不注入 GID_1 的备注
    msgs_g2 = br._build_messages(d, key_g2, "小红", "你好")
    msgs_p = br._build_messages(d, key_p, "", "你好")
    check("D3 他群与私聊不串入本群备注",
          not any(br._GN_HEADER in str(m.get("content") or "") for m in msgs_g2)
          and not any(br._GN_HEADER in str(m.get("content") or "") for m in msgs_p))

    # 4) 注入总长度受 800 字上限约束
    d_long = mkbot("d_inject_len")
    for i in range(10):
        br._gn_add(d_long, GID_1, ("条目%d：" % i) + "字" * 170, now=1000 + i)
    block = br._gn_format_block(d_long, GID_1)
    check("D4 多条长备注注入总长严格 ≤ 800 字且带省略尾注",
          0 < len(block) <= br._GN_INJECT_MAX_CHARS
          and block.startswith(br._GN_HEADER)
          and "条目9：" in block
          and "其余备注已省略" in block,
          "len=%d limit=%d" % (len(block), br._GN_INJECT_MAX_CHARS))


# ── E. 上下文压缩不影响群备注（_maybe_compress）──────────────────

def case_compression_isolation():
    reset_state()
    d = mkbot("e_compress")
    key = "g" + GID_1

    # 写入群备注 + 30 条长对话
    br._gn_add(d, GID_1, "主人交代：下周三全员停服维护", now=1000)
    br._gn_add(d, GID_1, "群里的小李其实是测试同学", now=1001)
    big_rows = [("user", "甲：" + "聊天气聊游戏聊日常" * 20 + " #%d" % i, "甲") for i in range(30)]
    br._remember_many(d, key, big_rows)

    captured_prompts = []
    real_window = br._ctx_window
    real_conf_for = br._conf_for
    real_llm = br._call_llm_sync

    br._ctx_window = lambda: 1500
    br._conf_for = lambda role="main": {"api": "http://127.0.0.1", "key": "k", "model": "fake-sum"}

    def fake_llm(conf, messages, max_tokens=900, temperature=0.2):
        captured_prompts.append(messages[0]["content"])
        return "大家聊了很久的天气、游戏和日常。"

    br._call_llm_sync = fake_llm
    try:
        compressed = asyncio.run(br._maybe_compress(d, key, appid=BOT_A))
    finally:
        br._ctx_window = real_window
        br._conf_for = real_conf_for
        br._call_llm_sync = real_llm

    check("E1 上下文压缩成功执行", compressed is True and len(captured_prompts) == 1,
          "compressed=%s prompts=%d" % (compressed, len(captured_prompts)))

    # 摘要 prompt 里完全没有群备注内容
    prompt_txt = captured_prompts[0] if captured_prompts else ""
    check("E2 群备注不参与上下文压缩（摘要 prompt 中不含群备注内容）",
          "停服维护" not in prompt_txt and "测试同学" not in prompt_txt and br._GN_HEADER not in prompt_txt)

    # 压缩后备注文件完好，且 _build_messages 同时带摘要与群备注独立 system 块
    after_items = br._gn_load(d, GID_1)
    msgs_after = br._build_messages(d, key, "乙", "最近有什么安排？")
    has_summary = any("此前对话摘要" in str(m.get("content") or "") and m["role"] == "system" for m in msgs_after)
    note_msgs = [m for m in msgs_after if br._GN_HEADER in str(m.get("content") or "") and m["role"] == "system"]
    check("E3 压缩后群备注原封不动，_build_messages 同时注入摘要与独立群备注 system 块",
          len(after_items) == 2 and has_summary and len(note_msgs) == 1
          and "停服维护" in note_msgs[0]["content"] and "测试同学" in note_msgs[0]["content"],
          "items=%d summary=%s notes=%r" % (len(after_items), has_summary, note_msgs))


def main():
    try:
        case_storage_and_crud()
        case_group_resolution()
        case_c2c_commands()
        case_context_injection()
        case_compression_isolation()
    finally:
        shutil.rmtree(BASE, ignore_errors=True)

    failed = [r for r in RESULTS if not r[1]]
    print("\nSummary: %d/%d passed" % (len(RESULTS) - len(failed), len(RESULTS)))
    if failed:
        for name, _, detail in failed:
            print("  FAILED: %s (%s)" % (name, detail))
        sys.exit(1)


if __name__ == "__main__":
    main()
