# -*- coding: utf-8 -*-
"""群公告读取 → 写快照 + 压缩后重读 + 入群欢迎提醒 + 内置欢迎语校验。

覆盖 5 项核心契约：
  A) 配置契约：group_admin/<gid>.json 的 announces 键 + _default.json 回落 + 默认 false
  B) _gm_announces：分页（上限页数/条数）、api/http 兼容、11253/11255 静默降级、
     10 分钟 TTL 缓存、同一 (bot, gid) 并发单飞（只打一次）
  C) 保存快照：带「可能过期，以群里为准」提示、超长截断、不覆盖已有记忆、同内容去重、
     开关关闭不请求/不写入、_build_messages 注入
  D) _maybe_compress：摘要落盘之后后台重读公告并重新写入快照（无递归、开关关时不触发）
  E) _gm_welcome_member_add：welcome.enabled + announces + 非空公告 → 发出欢迎语后追加
     对应人格口吻的「记得看群公告」提醒（6 人格 + 通用兜底，无括号动作、无「你必须」）

    cd andbna-app && python3 tests/test_group_announces.py
"""
import asyncio
import json
import os
import shutil
import sys
import tempfile
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "app", "src", "main", "python"))

import bot_runner as br  # noqa: E402

BASE = tempfile.mkdtemp(prefix="ga_ann_")
BOT_A = "ann_bot_A"
GID_1 = "11112222333344445555666677778888"
GID_2 = "AAAA2222333344445555666677778888"
RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append((name, bool(cond), detail))
    print(("PASS " if cond else "FAIL ") + name + (("  [%s]" % detail) if detail and not cond else ""))


def botdir(appid=BOT_A):
    d = os.path.join(BASE, appid)
    os.makedirs(d, exist_ok=True)
    return d


def write_admin_file(d, name, data):
    p = os.path.join(d, "group_admin", name + ".json")
    os.makedirs(os.path.dirname(p), exist_ok=True)
    with open(p, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False)
    # 确保文件系统 mtime_ns/size 变化能稳定被 _file_stamp 捕获
    st = os.stat(p)
    os.utime(p, ns=(st.st_atime_ns, st.st_mtime_ns + 1000000))


def write_persona(d, builtin, name):
    with open(os.path.join(d, "persona_meta.json"), "w", encoding="utf-8") as f:
        json.dump({"builtin": builtin, "name": name}, f, ensure_ascii=False)


class FakeHttp(object):
    def __init__(self, handler=None):
        self.calls = []
        self.handler = handler
        self.delay = 0.0

    async def request(self, route, **kw):
        params = dict(kw.get("params") or {})
        self.calls.append((route.method, route.path, params))
        if self.delay > 0:
            await asyncio.sleep(self.delay)
        if self.handler is not None:
            return self.handler(route, params)
        return {"announces": [], "next_cursor": ""}


class FakeApi(object):
    def __init__(self, http=None):
        self._http = http or FakeHttp()
        self.sent = []

    async def post_group_message(self, **kw):
        self.sent.append(kw)
        return {"id": "m_%d" % len(self.sent)}


def sent_texts(api):
    out = []
    for k in api.sent:
        md = k.get("markdown")
        if isinstance(md, dict):
            out.append(str(md.get("content") or ""))
        else:
            out.append(str(k.get("content") or ""))
    return out


def reset_state():
    br._base_dir = BASE
    br._gm_announce_cache_clear()
    with br._gm_lock:
        br._gm_conf_cache.clear()
        br._gm_welcome_mem.clear()
        br._gm_announce_reloading.clear()
        br._gm_names.clear()
    br._compress_try.clear()
    with br._lock:
        br._state["log_detail"].clear()
        br._state["log_simple"].clear()
        br._state["log"].clear()


# ── A. 配置契约 ─────────────────────────────────────────

def case_config_contract():
    reset_state()
    d = os.path.join(BASE, "cfg_bot")
    os.makedirs(d, exist_ok=True)

    c0 = br.group_admin_conf(d, GID_1)
    check("A1 无配置文件时 announces 默认 false", c0.get("announces") is False, repr(c0))

    write_admin_file(d, "_default", {"announces": True})
    c1 = br.group_admin_conf(d, GID_1)
    check("A2 无群文件时回落到 _default.json 的 announces=true", c1.get("announces") is True, repr(c1))

    write_admin_file(d, GID_1, {"enabled": True})
    c2 = br.group_admin_conf(d, GID_1)
    check("A3 群文件缺 announces 键时回落到 _default.json=true", c2.get("announces") is True, repr(c2))

    write_admin_file(d, GID_1, {"enabled": True, "announces": False})
    c3 = br.group_admin_conf(d, GID_1)
    check("A4 群文件显式 announces=false 覆盖 _default.json=true", c3.get("announces") is False, repr(c3))

    write_admin_file(d, "_default", {"announces": False})
    write_admin_file(d, GID_2, {"announces": True})
    c4 = br.group_admin_conf(d, GID_2)
    check("A5 群文件显式 announces=true 覆盖 _default.json=false", c4.get("announces") is True, repr(c4))

    c5 = br._gm_conf_of({"announces": True})
    check("A6 直接调 _gm_conf_of 返回 dict 含 announces 与 announce_welcome_remind 键（旧数据继承）",
          c5.get("announces") is True and c5.get("announce_welcome_remind") is True, repr(c5))

    # 新键 announce_welcome_remind 的独立配置与旧数据回落契约
    d_split = os.path.join(BASE, "cfg_bot_split")
    os.makedirs(d_split, exist_ok=True)
    cs0 = br.group_admin_conf(d_split, GID_1)
    check("A7 无配置文件时 announce_welcome_remind 默认 false",
          cs0.get("announce_welcome_remind") is False, repr(cs0))

    # 旧规则文件只有 announces=true，即使 _default.json 没写或为 false，新键默认继承本群 announces
    write_admin_file(d_split, "_default", {"announces": False, "announce_welcome_remind": False})
    write_admin_file(d_split, GID_1, {"announces": True})
    cs1 = br.group_admin_conf(d_split, GID_1)
    check("A8 旧群文件仅有 announces=true 时，announce_welcome_remind 继承为 true",
          cs1.get("announces") is True and cs1.get("announce_welcome_remind") is True, repr(cs1))

    # 旧规则文件只有 announces=false，即使 _default.json 全 true，新键也继承本群 announces=false
    write_admin_file(d_split, "_default", {"announces": True, "announce_welcome_remind": True})
    write_admin_file(d_split, GID_1, {"announces": False})
    cs2 = br.group_admin_conf(d_split, GID_1)
    check("A9 旧群文件仅有 announces=false 时，announce_welcome_remind 继承为 false",
          cs2.get("announces") is False and cs2.get("announce_welcome_remind") is False, repr(cs2))

    # _default.json 拆开配：群文件两键都没写时各自回落到 _default.json
    write_admin_file(d_split, "_default", {"announces": False, "announce_welcome_remind": True})
    write_admin_file(d_split, GID_2, {"enabled": True})
    cs3 = br.group_admin_conf(d_split, GID_2)
    check("A10 群文件两键均缺时分别回落 _default.json",
          cs3.get("announces") is False and cs3.get("announce_welcome_remind") is True, repr(cs3))

    # 群文件显式拆开：读公告=true + 提醒=false，以及 读公告=false + 提醒=true
    write_admin_file(d_split, GID_1, {"announces": True, "announce_welcome_remind": False})
    cs4 = br.group_admin_conf(d_split, GID_1)
    write_admin_file(d_split, GID_2, {"announces": False, "announce_welcome_remind": True})
    cs5 = br.group_admin_conf(d_split, GID_2)
    check("A11 群文件两键可独立开关（互不干扰）",
          cs4.get("announces") is True and cs4.get("announce_welcome_remind") is False
          and cs5.get("announces") is False and cs5.get("announce_welcome_remind") is True,
          (cs4, cs5))


# ── B. _gm_announces：分页 / 错误降级 / 缓存 / 并发单飞 ─────────

def case_fetch_and_cache():
    reset_state()

    # 1) 分页：3 页上限 & 100 条上限 & 支持裸 http 对象
    pages = {
        "": {
            "announces": (
                [{"type": "instruction", "content": "入群请先看群规", "pinned": False,
                  "publish_time": "2026-12-01T10:00:00+08:00"}]
                + [{"type": "announcement", "content": "公告-%d" % i, "pinned": (i == 0),
                    "publish_time": "2026-12-10T10:00:00+08:00"} for i in range(49)]
            ),
            "next_cursor": "c2",
        },
        "c2": {
            "announces": [{"type": "announcement", "content": "二页-%d" % i} for i in range(40)],
            "next_cursor": "c3",
        },
        "c3": {
            "announces": [{"type": "announcement", "content": "三页-%d" % i} for i in range(40)],
            "next_cursor": "c4",
        },
        "c4": {
            "announces": [{"type": "announcement", "content": "四页不该拉"}],
            "next_cursor": "",
        },
    }
    http = FakeHttp(lambda route, params: pages.get(params.get("cursor", ""), {"announces": [], "next_cursor": ""}))
    rows = asyncio.run(br._gm_announces(http, GID_1, appid=BOT_A))
    check("B1 分页拉取并受 100 条上限保护（兼容裸 http 对象）",
          len(rows) == 100 and len(http.calls) == 3 and rows[0]["type"] == "instruction",
          "len=%d calls=%d" % (len(rows), len(http.calls)))
    check("B2 首条请求路径与 query 正确（limit=50, cursor=''）",
          http.calls[0][0] == "GET" and "/announces" in http.calls[0][1]
          and http.calls[0][2].get("limit") == 50 and http.calls[0][2].get("cursor") == "",
          repr(http.calls[0]))

    # 2) 缓存命中（10 分钟 TTL 内不重打）
    calls_before = len(http.calls)
    rows2 = asyncio.run(br._gm_announces(http, GID_1, appid=BOT_A))
    check("B3 TTL 内命中缓存，不再发 HTTP 请求",
          len(rows2) == 100 and len(http.calls) == calls_before,
          "calls=%d->%d" % (calls_before, len(http.calls)))

    # 3) force=True 强制刷新绕过缓存
    rows3 = asyncio.run(br._gm_announces(http, GID_1, appid=BOT_A, force=True))
    check("B4 force=True 绕过缓存重新拉取",
          len(rows3) == 100 and len(http.calls) == calls_before + 3,
          "calls=%d->%d" % (calls_before, len(http.calls)))

    # 4) 并发单飞：同一 (bot, gid) 同时 5 个协程只打一次 HTTP
    reset_state()
    slow_http = FakeHttp(lambda route, params: {
        "announces": [{"type": "announcement", "content": "并发测试公告"}],
        "next_cursor": "",
    })
    slow_http.delay = 0.05
    slow_api = FakeApi(slow_http)

    async def _run_concurrent():
        return await asyncio.gather(*[
            br._gm_announces(slow_api, GID_1, appid=BOT_A) for _ in range(5)
        ])

    res_all = asyncio.run(_run_concurrent())
    check("B5 同一 (bot, gid) 并发 5 次只打 1 次 HTTP，结果一致",
          len(slow_http.calls) == 1 and all(len(r) == 1 and r[0]["content"] == "并发测试公告" for r in res_all),
          "calls=%d" % len(slow_http.calls))

    # 5) 无权限 / 错误码 11253 / 11255 静默记 detail 日志、返回 None、不抛异常
    reset_state()
    deny_http = FakeHttp(lambda route, params: {"code": 11253, "message": "no permission"})
    deny_api = FakeApi(deny_http)
    got_deny = asyncio.run(br._gm_announces(deny_api, GID_1, appid=BOT_A))
    detail_logs = list(br._state["log_detail"])
    check("B6 11253 无权限静默返回 None 并记 detail 日志",
          got_deny is None and any("11253" in ln and "群公告" in ln for ln in detail_logs),
          "got=%r logs=%r" % (got_deny, detail_logs[-3:]))

    # 11255 异常路径同样静默降级
    reset_state()
    def _raise_11255(route, params):
        raise RuntimeError("code=11255 api denied")
    err_api = FakeApi(FakeHttp(_raise_11255))
    got_err = asyncio.run(br._gm_announces(err_api, GID_2, appid=BOT_A))
    check("B7 11255 异常静默返回 None 不抛错", got_err is None, repr(got_err))


# ── C. 保存快照 + 截断 + 去重 + _build_messages 注入 ─────────

def case_memory_write_and_dedup():
    reset_state()
    d = os.path.join(BASE, "mem_bot")
    os.makedirs(d, exist_ok=True)
    key = "g" + GID_1

    # 先放几条已有对话，确认写公告绝不覆盖已有记忆
    br._remember_many(d, key, [
        ("user", "小明：今天天气不错", "小明"),
        ("assistant", "确实挺好", ""),
    ])

    anns = [
        {"type": "instruction", "content": "进群先看群规，禁止广告。",
         "publish_time": "2026-12-01T08:00:00+08:00", "pinned": False},
        {"type": "announcement", "content": "周末维护两小时。",
         "publish_time": "2026-12-15T12:00:00+08:00", "pinned": True},
    ]

    # 1) 开关关闭时不调用接口、不写快照
    api_off = FakeApi(FakeHttp(lambda r, p: {"announces": anns, "next_cursor": ""}))
    ok_off = asyncio.run(br._gm_sync_announces(d, GID_1, api=api_off, appid=BOT_A))
    rows_off = br._memory(d).get(key) or []
    check("C1 announces=false 时不拉接口也不写快照",
          ok_off is False and len(api_off._http.calls) == 0 and len(rows_off) == 2,
          "calls=%d rows=%d" % (len(api_off._http.calls), len(rows_off)))

    # 2) 开启后写入快照，保留原有对话，带「可能过期，以群内最新公告为准」语义
    write_admin_file(d, GID_1, {"announces": True})
    ok_on = asyncio.run(br._gm_sync_announces(d, GID_1, api=api_off, appid=BOT_A))
    rows1 = br._memory(d).get(key) or []
    ann_text = br._gm_snapshot(d, GID_1)
    check("C2 写入快照不破坏已有对话，格式含入群须知/置顶公告与过期提示",
          ok_on is True and rows1 == rows_off
          and rows1[0][1] == "小明：今天天气不错" and rows1[1][1] == "确实挺好"
          and "[入群须知]" in ann_text and "[置顶公告]" in ann_text
          and "可能过期" in ann_text and "以群内最新公告为准" in ann_text,
          "len=%d text=%s" % (len(rows1), ann_text[:120]))

    # 3) 重复写入去重：相同内容不堆叠
    ok_dup = br._gm_remember_announces(d, GID_1, anns, appid=BOT_A)
    rows2 = br._memory(d).get(key) or []
    check("C3 相同公告重复写入自动去重，不堆叠",
          ok_dup is False and rows2 == rows_off and br._gm_snapshot(d, GID_1) == ann_text, "ok=%s len=%d" % (ok_dup, len(rows2)))

    # 4) 公告内容变化时覆盖快照
    anns2 = [{"type": "announcement", "content": "活动改期到周日晚 8 点。"}]
    ok_chg = br._gm_remember_announces(d, GID_1, anns2, appid=BOT_A)
    rows3 = br._memory(d).get(key) or []
    check("C4 公告更新后只保留最新快照",
          ok_chg is True and rows3 == rows_off
          and "活动改期到周日晚 8 点" in br._gm_snapshot(d, GID_1)
          and "周末维护" not in str(br._build_messages(d, key, "", "你好")),
          "len=%d" % len(rows3))

    # 5) 超长截断
    huge = [{"type": "announcement", "content": ("长公告内容%d：" % i) + "字" * 400} for i in range(20)]
    fmt_huge = br._gm_format_announces(huge)
    check("C5 超长公告被安全截断在 _GM_ANNOUNCE_MAX_CHARS 内",
          0 < len(fmt_huge) <= br._GM_ANNOUNCE_MAX_CHARS and "省略" in fmt_huge,
          "len=%d limit=%d" % (len(fmt_huge), br._GM_ANNOUNCE_MAX_CHARS))

    # 6) _build_messages 注入验证（含超过 _SUMMARY_KEEP 条聊天后仍可见）
    for i in range(15):
        br._remember_many(d, key, [("user", "路人：闲聊 %d" % i, "路人")])
    msgs = br._build_messages(d, key, "小明", "群活动什么时候？")
    check("C6 超过 12 条新对话后 _build_messages 仍把最新群公告带进上下文（且仅 1 次）",
          sum(1 for m in msgs if "活动改期到周日晚 8 点" in str(m.get("content") or "")) == 1,
          "count=%d" % sum(1 for m in msgs if "活动改期到周日晚 8 点" in str(m.get("content") or "")))


# ── D. 上下文压缩后重读（_maybe_compress）────────────────────

def case_post_compress_reload():
    reset_state()
    d = os.path.join(BASE, "cmp_bot")
    os.makedirs(d, exist_ok=True)
    key = "g" + GID_1
    write_admin_file(d, GID_1, {"announces": True})

    # 写初始公告 + 30 条长对话，验证快照不占历史行
    init_ann = [{"type": "instruction", "content": "压缩测试入群须知：严禁刷屏。"}]
    br._gm_remember_announces(d, GID_1, init_ann, appid=BOT_A)
    big_rows = [("user", "甲：" + "聊天气聊游戏聊日常" * 20 + " #%d" % i, "甲") for i in range(30)]
    br._remember_many(d, key, big_rows)

    # 先预热 10 分钟缓存，证明压缩后会 force=True 强制重拉
    fetch_count = {"n": 0}
    def _ann_handler(route, params):
        fetch_count["n"] += 1
        return {"announces": init_ann if fetch_count["n"] == 1 else [{"content": "重读后新内容"}],
                "next_cursor": ""}

    api = FakeApi(FakeHttp(_ann_handler))
    asyncio.run(br._gm_announces(api, GID_1, appid=BOT_A))
    check("D0 预热缓存已触发 1 次接口", fetch_count["n"] == 1, "n=%d" % fetch_count["n"])

    # 挂进 _bots[BOT_A] 让 _maybe_compress 能经 _bot_api_of 找到 api
    class _FakeClient(object):
        def __init__(self, a):
            self.api = a
    with br._lock:
        br._bots[BOT_A] = {"client": _FakeClient(api), "alive": True}

    real_window = br._ctx_window
    real_conf_for = br._conf_for
    real_llm = br._call_llm_sync
    llm_calls = {"n": 0}

    def _fake_llm(conf, msgs, max_tokens=900, temperature=0.2):
        llm_calls["n"] += 1
        return "大家聊了天气游戏日常。"

    br._ctx_window = lambda: 200
    br._conf_for = lambda slot="main": {"api": "http://mock", "key": "k", "model": "mock-sum"}
    br._call_llm_sync = _fake_llm
    try:
        async def _run_compress():
            ok = await br._maybe_compress(d, key, BOT_A)
            # 等待后台重读任务跑完
            pending = [t for t in list(br._gm_bg_tasks) if not t.done()]
            if pending:
                await asyncio.gather(*pending)
            return ok

        ok_cmp = asyncio.run(_run_compress())
    finally:
        br._ctx_window = real_window
        br._conf_for = real_conf_for
        br._call_llm_sync = real_llm
        with br._lock:
            br._bots.pop(BOT_A, None)

    rows_after = br._memory(d).get(key) or []
    check("D1 _maybe_compress 落盘成功且只调 1 次摘要模型（无递归）",
          ok_cmp is True and llm_calls["n"] == 1,
          "ok=%s llm=%d" % (ok_cmp, llm_calls["n"]))
    check("D2 压缩后强制重新拉了一次群公告（绕过 10 分钟缓存）",
          fetch_count["n"] == 2, "fetch_count=%d" % fetch_count["n"])
    check("D3 压缩后群公告快照独立于对话",
          not any(br._gm_is_announce_row(r) for r in rows_after)
          and "压缩测试入群须知" not in br._gm_snapshot(d, GID_1)
          and "重读后新内容" in br._gm_snapshot(d, GID_1),
          "tail_last=%s" % (rows_after[-1][1][:60] if rows_after else ""))

    # 开关关闭时，压缩不应触发公告拉取
    reset_state()
    d2 = os.path.join(BASE, "cmp_bot_off")
    os.makedirs(d2, exist_ok=True)
    write_admin_file(d2, GID_2, {"announces": False})
    br._remember_many(d2, "g" + GID_2, big_rows)
    off_calls = {"n": 0}
    api_off = FakeApi(FakeHttp(lambda r, p: (off_calls.__setitem__("n", off_calls["n"] + 1)
                                             or {"announces": init_ann, "next_cursor": ""})))
    with br._lock:
        br._bots[BOT_A] = {"client": _FakeClient(api_off), "alive": True}
    br._ctx_window = lambda: 200
    br._conf_for = lambda slot="main": {"api": "http://mock", "key": "k", "model": "mock-sum"}
    br._call_llm_sync = _fake_llm
    try:
        async def _run_compress_off():
            ok = await br._maybe_compress(d2, "g" + GID_2, BOT_A)
            pending = [t for t in list(br._gm_bg_tasks) if not t.done()]
            if pending:
                await asyncio.gather(*pending)
            return ok
        ok_off = asyncio.run(_run_compress_off())
    finally:
        br._ctx_window = real_window
        br._conf_for = real_conf_for
        br._call_llm_sync = real_llm
        with br._lock:
            br._bots.pop(BOT_A, None)
    check("D4 announces=false 时压缩后不拉群公告",
          ok_off is True and off_calls["n"] == 0, "ok=%s calls=%d" % (ok_off, off_calls["n"]))


# ── E. 入群欢迎提醒（_gm_welcome_member_add）──────────────────

def case_welcome_announce_reminder():
    reset_state()
    d = os.path.join(BASE, "wel_bot")
    os.makedirs(d, exist_ok=True)
    real_jitter = br._GM_CLAIM_JITTER
    br._GM_CLAIM_JITTER = 0.0
    try:
        # 1) 6 个内置人格 + 通用兜底，welcome=on & announces=on & 非空公告 → 欢迎语之后追加对应人格提醒
        anns = [{"type": "instruction", "content": "欢迎进群，请先阅读群规。"}]
        for idx, pname in enumerate(("奥黛塔", "哥伦比娅", "桑多涅", "沃雅妮莎", "鲸鱼娘", "猫娘")):
            reset_state()
            write_persona(d, True, pname + "-完整")
            write_admin_file(d, GID_1, {"announces": True, "welcome": {"enabled": True, "at": True, "text": ""}})
            api = FakeApi(FakeHttp(lambda r, p: {"announces": anns, "next_cursor": ""}))
            ev = br._GmMemberEvent(api, {"d": {"group_openid": GID_1, "member_openid": "MEM_%d" % idx}})
            ok = asyncio.run(br.group_admin_member_add(BOT_A, d, ev))
            texts = sent_texts(api)
            expect_w = br._GM_WELCOME_BUILTIN[pname]
            expect_r = br._GM_ANNOUNCE_REMIND_BUILTIN[pname]
            check("E1-%s 欢迎语后追加该人格口吻群公告提醒" % pname,
                  ok is True and len(texts) == 2 and expect_w in texts[0] and texts[1] == expect_r,
                  "texts=%r" % (texts,))

        # 2) 自定义人格 → 走通用提醒兜底
        reset_state()
        write_persona(d, False, "自定义：小雪")
        write_admin_file(d, GID_1, {"announces": True, "welcome": {"enabled": True, "at": False, "text": "欢迎光临"}})
        api = FakeApi(FakeHttp(lambda r, p: {"announces": anns, "next_cursor": ""}))
        ev = br._GmMemberEvent(api, {"d": {"group_openid": GID_1, "member_openid": "MEM_CUSTOM"}})
        ok = asyncio.run(br.group_admin_member_add(BOT_A, d, ev))
        texts = sent_texts(api)
        check("E2 自定义人格走通用群公告提醒兜底",
              ok is True and len(texts) == 2 and texts[0] == "欢迎光临"
              and texts[1] == br._GM_ANNOUNCE_REMIND_GENERIC,
              "texts=%r" % (texts,))

        # 3) 公告为空 → 只发欢迎语，不追加提醒
        reset_state()
        write_persona(d, True, "奥黛塔")
        write_admin_file(d, GID_1, {"announces": True, "welcome": {"enabled": True, "at": False, "text": ""}})
        api_empty = FakeApi(FakeHttp(lambda r, p: {"announces": [], "next_cursor": ""}))
        ev = br._GmMemberEvent(api_empty, {"d": {"group_openid": GID_1, "member_openid": "MEM_EMPTY"}})
        ok = asyncio.run(br.group_admin_member_add(BOT_A, d, ev))
        texts = sent_texts(api_empty)
        check("E3 公告为空时不追加提醒（只发 1 条欢迎语）",
              ok is True and len(texts) == 1, "texts=%r" % (texts,))

        # 4) 公告接口报 11253 → 只发欢迎语，不影响欢迎
        reset_state()
        api_deny = FakeApi(FakeHttp(lambda r, p: {"code": 11253, "message": "denied"}))
        ev = br._GmMemberEvent(api_deny, {"d": {"group_openid": GID_1, "member_openid": "MEM_DENY"}})
        ok = asyncio.run(br.group_admin_member_add(BOT_A, d, ev))
        texts = sent_texts(api_deny)
        check("E4 公告接口 11253 无权限时欢迎照发、不追加提醒",
              ok is True and len(texts) == 1, "texts=%r" % (texts,))

        # 5) announces=false → 不调公告接口、不追加提醒
        reset_state()
        write_admin_file(d, GID_1, {"announces": False, "welcome": {"enabled": True, "at": False, "text": ""}})
        api_off = FakeApi(FakeHttp(lambda r, p: {"announces": anns, "next_cursor": ""}))
        ev = br._GmMemberEvent(api_off, {"d": {"group_openid": GID_1, "member_openid": "MEM_OFF"}})
        ok = asyncio.run(br.group_admin_member_add(BOT_A, d, ev))
        texts = sent_texts(api_off)
        check("E5 announces=false 时不查公告、不追加提醒",
              ok is True and len(texts) == 1 and len(api_off._http.calls) == 0,
              "texts=%r calls=%d" % (texts, len(api_off._http.calls)))

        # 6) welcome.enabled=false（即使 announces=true）→ 什么都不发
        reset_state()
        write_admin_file(d, GID_1, {"announces": True, "welcome": {"enabled": False, "at": False, "text": ""}})
        api_woff = FakeApi(FakeHttp(lambda r, p: {"announces": anns, "next_cursor": ""}))
        ev = br._GmMemberEvent(api_woff, {"d": {"group_openid": GID_1, "member_openid": "MEM_WOFF"}})
        ok = asyncio.run(br.group_admin_member_add(BOT_A, d, ev))
        check("E6 welcome.enabled=false 时欢迎和提醒都不发",
              ok is False and len(api_woff.sent) == 0 and len(api_woff._http.calls) == 0,
              "sent=%d calls=%d" % (len(api_woff.sent), len(api_woff._http.calls)))

        # 7) announces=true & announce_welcome_remind=false → 查公告并落快照，但不发「记得看群公告」提醒
        reset_state()
        d_s1 = os.path.join(BASE, "wel_bot_read_only")
        os.makedirs(d_s1, exist_ok=True)
        write_persona(d_s1, True, "奥黛塔-完整")
        write_admin_file(d_s1, GID_1, {
            "announces": True,
            "announce_welcome_remind": False,
            "welcome": {"enabled": True, "at": False, "text": ""},
        })
        api_ro = FakeApi(FakeHttp(lambda r, p: {"announces": anns, "next_cursor": ""}))
        ev = br._GmMemberEvent(api_ro, {"d": {"group_openid": GID_1, "member_openid": "MEM_RO"}})
        ok = asyncio.run(br.group_admin_member_add(BOT_A, d_s1, ev))
        texts = sent_texts(api_ro)
        snap = br._gm_snapshot(d_s1, GID_1)
        check("E7 announces=true & announce_welcome_remind=false → 读公告进快照，但不发提醒",
              ok is True and len(api_ro._http.calls) == 1
              and "欢迎进群，请先阅读群规" in snap
              and len(texts) == 1 and br._GM_WELCOME_BUILTIN["奥黛塔"] in texts[0],
              "texts=%r calls=%d snap=%r" % (texts, len(api_ro._http.calls), snap[:60]))

        # 8) announces=false & announce_welcome_remind=true → 不拉公告接口/不写快照/不进上下文，但仍发提醒
        reset_state()
        d_s2 = os.path.join(BASE, "wel_bot_remind_only")
        os.makedirs(d_s2, exist_ok=True)
        write_persona(d_s2, True, "猫娘-完整")
        write_admin_file(d_s2, GID_1, {
            "announces": False,
            "announce_welcome_remind": True,
            "welcome": {"enabled": True, "at": False, "text": ""},
        })
        api_rm = FakeApi(FakeHttp(lambda r, p: {"announces": anns, "next_cursor": ""}))
        ev = br._GmMemberEvent(api_rm, {"d": {"group_openid": GID_1, "member_openid": "MEM_RM"}})
        ok = asyncio.run(br.group_admin_member_add(BOT_A, d_s2, ev))
        texts = sent_texts(api_rm)
        snap2 = br._gm_snapshot(d_s2, GID_1)
        msgs2 = br._build_messages(d_s2, "g" + GID_1, "小明", "群公告写的啥？")
        check("E8 announces=false & announce_welcome_remind=true → 不查公告不写快照，但欢迎后照发提醒",
              ok is True and len(api_rm._http.calls) == 0 and snap2 == ""
              and not any("群公告" in str(m.get("content") or "") and "入群须知" in str(m.get("content") or "") for m in msgs2)
              and len(texts) == 2
              and br._GM_WELCOME_BUILTIN["猫娘"] in texts[0]
              and texts[1] == br._GM_ANNOUNCE_REMIND_BUILTIN["猫娘"],
              "texts=%r calls=%d snap=%r" % (texts, len(api_rm._http.calls), snap2))

        # 9) announce_welcome_remind=true + welcome.enabled=false → 同样什么都不发
        reset_state()
        write_admin_file(d_s2, GID_2, {
            "announces": False,
            "announce_welcome_remind": True,
            "welcome": {"enabled": False, "at": False, "text": ""},
        })
        api_rm_off = FakeApi(FakeHttp(lambda r, p: {"announces": anns, "next_cursor": ""}))
        ev = br._GmMemberEvent(api_rm_off, {"d": {"group_openid": GID_2, "member_openid": "MEM_RMOFF"}})
        ok = asyncio.run(br.group_admin_member_add(BOT_A, d_s2, ev))
        check("E9 welcome.enabled=false（即使 announce_welcome_remind=true）→ 什么都不发",
              ok is False and len(api_rm_off.sent) == 0 and len(api_rm_off._http.calls) == 0,
              "sent=%d calls=%d" % (len(api_rm_off.sent), len(api_rm_off._http.calls)))
    finally:
        br._GM_CLAIM_JITTER = real_jitter


def main():
    try:
        case_config_contract()
        case_fetch_and_cache()
        case_memory_write_and_dedup()
        case_post_compress_reload()
        case_welcome_announce_reminder()
    finally:
        shutil.rmtree(BASE, ignore_errors=True)
    ok = sum(1 for _n, c, _d in RESULTS if c)
    total = len(RESULTS)
    print("\n==== 群公告与欢迎提醒：%d/%d 通过 ====" % (ok, total))
    return 0 if ok == total else 1


if __name__ == "__main__":
    sys.exit(main())
