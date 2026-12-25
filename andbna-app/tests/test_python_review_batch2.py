# -*- coding: utf-8 -*-
"""第二批 Python 审查修复的行为用例：#18 / #19 / #22 / #24 / #26 / #29。

    cd andbna-app && python3 tests/test_python_review_batch2.py

不联网、不装 app：HTTP 出口用 br._http_open 打桩，_save_json 用线程名记录。
"""
import asyncio
import json
import os
import re
import shutil
import sys
import tempfile
import threading
import time
import urllib.parse
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "app", "src", "main", "python"))

import bot_runner as br  # noqa: E402

RESULTS = []


def check(name, ok, detail=""):
    RESULTS.append((name, bool(ok), str(detail)))
    print(("PASS " if ok else "FAIL ") + name + (("   " + str(detail)) if detail else ""))


def write_json(path, obj):
    d = os.path.dirname(path)
    if d and not os.path.isdir(d):
        os.makedirs(d)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False)
    return path


def logs():
    return list(br._state["log"]) + list(br._state["log_detail"])


class FakeAuthor(object):
    def __init__(self, oid):
        self.member_openid = oid
        self.user_openid = oid
        self.id = oid
        self.bot = False


class FakeApi(object):
    def __init__(self):
        self.sent = []

    async def post_group_message(self, **kw):
        self.sent.append(dict(kw))

    async def post_c2c_message(self, **kw):
        self.sent.append(dict(kw))


class FakeMsg(object):
    def __init__(self, mid, text, oid="FAKE_U1", gid="FAKE_GID", mentions=None, api=None):
        self.id = mid
        self.content = text
        self.group_openid = gid
        self.author = FakeAuthor(oid)
        self.mentions = mentions or []
        self.raw = {}
        self._api = api if api is not None else FakeApi()


def fresh_base():
    tmp = tempfile.mkdtemp(prefix="review2_")
    base = os.path.join(tmp, "localbot")
    os.makedirs(base, exist_ok=True)
    return tmp, base


# ── #18 日志脱敏 / 对外固定文案 ─────────────────────────────────
def test_redaction():
    print("[18] 日志脱敏")
    s = br._redact_secrets(
        "POST https://api.x.com/v1/chat?key=sk-abcdef123456&x=1 "
        "Authorization: Bearer abcdef123456 SESSDATA=zzz; sk-abcdef123456")
    check("18a URL query 与 sk-/Bearer/SESSDATA 全部脱敏",
          "abcdef123456" not in s and "SESSDATA=zzz" not in s and "?key=" not in s, s)

    old_base, old_lp, old_dp = br._base_dir, br._log_path, br._log_detail_path
    tmp, base = fresh_base()
    try:
        write_json(os.path.join(base, "llm.json"), {"log_level": "simple"})
        br._base_dir = base
        br._log_path = os.path.join(base, "local_bot.log")
        br._log_detail_path = ""
        del br._state["log"][:]
        del br._state["log_detail"][:]
        br.log("失败 url=https://h/x?token=SECRET_TOKEN sk-abc123456789", cat="错误")
        got = logs()
        check("18b log() 落内存前已脱敏",
              got and "SECRET_TOKEN" not in got[-1] and "sk-abc123456789" not in got[-1], got[-1:])
    finally:
        br._base_dir, br._log_path, br._log_detail_path = old_base, old_lp, old_dp
        shutil.rmtree(tmp, ignore_errors=True)

    # _reply 异常对外只给固定文案
    tmp, base = fresh_base()
    bd = os.path.join(base, "bErr")
    os.makedirs(bd, exist_ok=True)
    try:
        write_json(os.path.join(base, "llm.json"), {
            "api": "http://127.0.0.1:1/chat/completions", "key": "test-key",
            "model": "m", "web_search_enabled": False})
        br._base_dir = base
        br.set_llm("", "", "")
        real_llm = br._call_llm_sync

        def boom(conf, msgs, *a, **kw):
            raise RuntimeError("401 AT https://relay.example/v1?key=sk-secret987654")

        br._call_llm_sync = boom
        try:
            reply = asyncio.run(br._reply("bErr", bd, "gERR", "", "在吗"))
        finally:
            br._call_llm_sync = real_llm
        check("18c _reply 异常返回固定文案（不带 URL / Key）",
              "失败" in reply and "sk-" not in reply and "relay.example" not in reply, reply)
        all_logs = "\n".join(logs())
        check("18d 异常日志里也没有 Key", "sk-secret987654" not in all_logs, all_logs[-120:])
    finally:
        br._base_dir = old_base
        shutil.rmtree(tmp, ignore_errors=True)


# ── #19 HTTP 安全 / 防 OOM ─────────────────────────────────────
def test_http_safety():
    print("[19] HTTP 安全与防 OOM")
    Handler = br._make_safe_redirect_handler()
    h = Handler()
    req = urllib.request.Request(
        "https://api.example.com/v1/chat",
        headers={"Authorization": "Bearer sk-x", "Cookie": "SESSDATA=abc"})
    new = h.redirect_request(req, None, 302, "", {}, "https://evil.example.net/steal")
    check("19a 跨主机重定向剥掉 Authorization / Cookie",
          new is not None and new.get_header("Authorization") is None
          and new.get_header("Cookie") is None,
          dict(new.header_items()) if new else None)
    same = h.redirect_request(req, None, 302, "", {}, "https://api.example.com/v2")
    check("19b 同源重定向保留凭据",
          same is not None and same.get_header("Authorization") == "Bearer sk-x",
          dict(same.header_items()) if same else None)
    down = h.redirect_request(req, None, 302, "", {}, "http://api.example.com/v2")
    check("19c https→http 降级也剥掉凭据",
          down is not None and down.get_header("Authorization") is None, None)
    bad = h.redirect_request(req, None, 302, "", {}, "file:///etc/passwd")
    check("19d 重定向到 file:// 被拒", bad is None, bad)

    calls = []

    class FakeResp(object):
        def __init__(self, body):
            self.body = body
            self.url = "https://www.bilibili.com/video/BVx"

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

        def geturl(self):
            return self.url

        def read(self, n=None):
            calls.append(n)
            return self.body[:n] if n else self.body

    real_http = br._http_open
    br._http_open = lambda req, timeout=None: FakeResp(b"{" + b" " * 100)
    try:
        final, body = br._video_open("https://www.bilibili.com/x")
        check("19e _video_open 读取带字节上限",
              calls and calls[-1] == br._VIDEO_BODY_MAX and len(body) <= br._VIDEO_BODY_MAX,
              calls[-1:])
        br._bili_landing("https://b23.tv/abc")
        check("19f _bili_landing 只读 ≤64KB", calls[-1] == br._VIDEO_LANDING_MAX, calls[-1:])
    finally:
        br._http_open = real_http

    for bad_url, why in (("file:///etc/passwd", "file"),
                         ("http://127.0.0.1/a.png", "127.0.0.1"),
                         ("http://192.168.1.2/x.png", "192.168")):
        got = br._image_data_url(bad_url, "b", "x.png")
        check("19g _image_data_url 拒绝 %s" % why, got is None, got)

    err = ""
    try:
        br._video_open("file:///etc/passwd")
    except Exception as e:
        err = str(e)
    check("19h _video_open 拒绝 file://", "不允许" in err, err)

    # group_info 的 gid 做 quote（不能注入 query）
    seen_url = {}

    class JsonResp(object):
        def __init__(self, obj):
            self.b = json.dumps(obj).encode("utf-8")

        def __enter__(self):
            return self

        def __exit__(self, *a):
            return False

        def read(self, n=None):
            seen_url["limit"] = n
            return self.b[:n] if n else self.b

    real_tok, real_http = br._app_access_token, br._http_open
    br._app_access_token = lambda appid, secret: "TOK"
    br._http_open = lambda req, timeout=None: (seen_url.setdefault("url", req.full_url),
                                               JsonResp({"group_name": "G", "group_member_num": 3}))[1]
    try:
        gid = "a/b?c=1#d"
        out = json.loads(br.group_info("app", "sec", gid))
    finally:
        br._app_access_token, br._http_open = real_tok, real_http
    q = urllib.parse.quote(gid, safe="")
    check("19i group_info 的 gid 已 URL 编码且读有上限",
          out.get("ok") is True and q in seen_url.get("url", "")
          and "a/b?c=1" not in seen_url.get("url", "")
          and seen_url.get("limit") == br._HTTP_SMALL_MAX,
          seen_url)


# ── #22 索引缓存 / 摘要水位 / URL 正则 ──────────────────────────
def test_idx_and_compress():
    print("[22] msg_idx 缓存 / covered / 视频 URL 正则")
    tmp, base = fresh_base()
    bd = os.path.join(base, "bIdx")
    os.makedirs(bd, exist_ok=True)
    try:
        br._gm_msg_idx.clear()
        br._gm_msg_idx_ts.clear()
        path = br._gm_msg_idx_path(bd)
        br._gm_msg_idx_ts[path] = time.time()      # 落在 5 秒合并窗口内：不落盘
        br._msg_idx_put(bd, "IDX_PENDING", "MID_PENDING")
        write_json(path, {"IDX_FILE": "MID_FILE"})

        v = br._msg_idx_find(bd, "IDX_MISSING")
        check("22a 未命中返回空串", v == "", v)
        check("22b 未命中不再丢弃未落盘的内存映射",
              br._msg_idx_find(bd, "IDX_PENDING") == "MID_PENDING",
              br._msg_idx_find(bd, "IDX_PENDING"))
        check("22c 同时能读到盘上别的进程写的映射",
              br._msg_idx_find(bd, "IDX_FILE") == "MID_FILE",
              br._msg_idx_find(bd, "IDX_FILE"))
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    # _style_answer 不再被视频正则吞词（Dr.Li / e.g / Foo.Bar 这类普通词）
    ans = br._style_answer("Dr.Li 说 e.g 这样，版本 Foo.Bar，看 https://example.com/x 就懂")
    check("22d #搜 正文保留普通词且只删真 URL",
          all(w in ans for w in ("Dr.Li", "e.g", "Foo.Bar"))
          and "example.com" not in ans, ans)
    check("22e 视频链接识别仍认 b23 短链",
          any(x.get("kind") == "bili" for x in br._video_links("看 https://b23.tv/AbC123")),
          br._video_links("看 https://b23.tv/AbC123"))

    # covered 随行裁剪左移
    tmp, base = fresh_base()
    bd = os.path.join(base, "bCov")
    os.makedirs(bd, exist_ok=True)
    try:
        key = "gCOV"
        rows = {"user", "m"}
        h = {key: [["user", "m%d" % i, 1, ""] for i in range(350)]}
        br._save_json(br._memory_path(bd), h, compact=True, cache_obj=True)
        sp = br._summary_path(bd, key)
        os.makedirs(os.path.dirname(sp), exist_ok=True)
        br._save_json(sp, {"summary": "旧摘要", "covered": 150})
        br._remember_many(bd, key, [("user", "x%d" % i, "") for i in range(51)])
        d = br._load_json(sp, {})
        check("22f 记忆裁掉 100 条后 covered 150→50（不漂移）",
              int(d.get("covered") or -1) == 50 and len(br._memory(bd)[key]) == 301,
              (d.get("covered"), len(br._memory(bd)[key])))
    finally:
        br._gm_msg_idx.clear()
        br._gm_msg_idx_ts.clear()
        br._gm_msg_ts.clear()
        shutil.rmtree(tmp, ignore_errors=True)

    # 摘要接口失败也写 _compress_try（不再每条消息反复撞）
    tmp, base = fresh_base()
    bd = os.path.join(base, "bFail")
    os.makedirs(bd, exist_ok=True)
    try:
        write_json(os.path.join(base, "llm.json"), {
            "api": "http://127.0.0.1:1/chat/completions", "key": "test-key",
            "model": "m", "context_window": 40, "web_search_enabled": False})
        br._base_dir = base
        br.set_llm("", "", "")
        br._remember_many(bd, "gFAIL", [("user", "很长的一句话" * 20, "")] * 10)
        br._compress_try.clear()
        real_llm = br._call_llm_sync
        br._call_llm_sync = lambda *a, **kw: (_ for _ in ()).throw(RuntimeError("boom"))
        try:
            ok = asyncio.run(br._maybe_compress(bd, "gFAIL", "bFail"))
        finally:
            br._call_llm_sync = real_llm
        check("22g 摘要调用失败也记 _compress_try",
              ok is False and (bd, "gFAIL") in br._compress_try,
              (ok, list(br._compress_try.keys())[:2]))
    finally:
        br._base_dir = ""
        shutil.rmtree(tmp, ignore_errors=True)


# ── #24 轮询 / 双轨写盘 / 事件循环外落盘 ────────────────────────
def test_power_and_io():
    print("[24] _arc_loop / log 双轨 / fsync 离事件循环")
    calls = []
    real_flush, real_daily = br._arc_flush, br._arc_daily
    br._arc_flush = lambda *a, **kw: (calls.append("f"), real_flush(*a, **kw))[1]
    br._arc_daily = lambda *a, **kw: (calls.append("d"), real_daily(*a, **kw))[1]
    try:
        with br._arc_lock:
            del br._arc_buf[:]
        th = threading.Thread(target=br._arc_loop, daemon=True)
        th.start()
        time.sleep(0.7)
        check("24a 空缓冲 0.7 秒内 _arc_loop 不空转（旧实现 0.5 秒就会醒）",
              calls == [], calls)
    finally:
        br._arc_flush, br._arc_daily = real_flush, real_daily

    # log() 简洁视角不落 detail.log，详细视角才落
    old_base, old_lp, old_dp = br._base_dir, br._log_path, br._log_detail_path
    tmp, base = fresh_base()
    try:
        write_json(os.path.join(base, "llm.json"), {"log_level": "simple", "_pad": "s"})
        br._base_dir = base
        br._log_path = os.path.join(base, "local_bot.log")
        br._log_detail_path = ""
        br.log("简洁只写一轨", cat="系统")
        detail_file = os.path.join(base, "local_bot.detail.log")
        check("24b 简洁视角不创建 detail.log", not os.path.exists(detail_file), detail_file)
        write_json(os.path.join(base, "llm.json"), {"log_level": "detail", "_pad": "dd"})
        br.log("详细才写技术轨", cat="系统", lv="detail")
        check("24c 详细视角才写 detail.log",
              os.path.exists(detail_file)
              and "详细才写技术轨" in open(detail_file, encoding="utf-8").read(),
              detail_file)
    finally:
        br._base_dir, br._log_path, br._log_detail_path = old_base, old_lp, old_dp
        shutil.rmtree(tmp, ignore_errors=True)

    # msg_idx 的 due 落盘在后台线程，仍带 fsync 写到文件
    tmp, base = fresh_base()
    bd = os.path.join(base, "bIO")
    os.makedirs(bd, exist_ok=True)
    try:
        br._gm_msg_idx.clear()
        br._gm_msg_idx_ts.clear()
        path = br._gm_msg_idx_path(bd)
        threads = []
        real_save = br._save_json

        def spy_save(p, *a, **kw):
            threads.append((str(p), threading.current_thread().name))
            return real_save(p, *a, **kw)

        br._save_json = spy_save
        try:
            br._msg_idx_put(bd, "IDX_BG", "MID_BG", "bIO")
            t0 = time.time()
            content = ""
            while time.time() - t0 < 3.0:
                try:
                    content = open(path, encoding="utf-8").read()
                except OSError:
                    content = ""
                if "MID_BG" in content:
                    break
                time.sleep(0.01)
        finally:
            br._save_json = real_save
        wrote = [n for (p, n) in threads if p == path]
        check("24d msg_idx 落盘由后台线程完成（不占事件循环）且文件确已写入",
              "MID_BG" in content and wrote and all(n != "MainThread" for n in wrote),
              (content[:60], wrote))
    finally:
        br._gm_msg_idx.clear()
        br._gm_msg_idx_ts.clear()
        shutil.rmtree(tmp, ignore_errors=True)

    # _reply 的记忆落盘（fsync）也走线程
    tmp, base = fresh_base()
    bd = os.path.join(base, "bMem")
    os.makedirs(bd, exist_ok=True)
    try:
        write_json(os.path.join(base, "llm.json"), {
            "api": "http://127.0.0.1:1/chat/completions", "key": "test-key",
            "model": "m", "web_search_enabled": False})
        br._base_dir = base
        br.set_llm("", "", "")
        marks = []
        real_remember = br._remember_many

        def spy_remember(*a, **kw):
            marks.append(threading.current_thread() is threading.main_thread())
            return real_remember(*a, **kw)

        real_llm = br._call_llm_sync
        br._call_llm_sync = lambda conf, msgs, *a, **kw: "记忆线程测试"
        br._remember_many = spy_remember
        try:
            asyncio.run(br._reply("bMem", bd, "gMEM", "", "在吗"))
        finally:
            br._call_llm_sync = real_llm
            br._remember_many = real_remember
        rows = br._memory(bd).get("gMEM") or []
        check("24e _reply 的 memory.json fsync 在工作线程、结果已落盘",
              marks and not any(marks)
              and any(r[0] == "assistant" and r[1] == "记忆线程测试" for r in rows),
              (marks, rows[-1:] if rows else rows))
    finally:
        br._base_dir = ""
        shutil.rmtree(tmp, ignore_errors=True)


# ── #26 记忆回滚 / @ 降级 / 跨午夜问候 / 内存表上限 ──────────────
def test_group_send_and_tables():
    print("[26] _group_send 回滚 / ⟦AT0⟧ / 问候 / 有界表")
    old_base = br._base_dir
    tmp, base = fresh_base()
    bd = os.path.join(base, "bRoll")
    os.makedirs(bd, exist_ok=True)
    try:
        write_json(os.path.join(base, "llm.json"), {"log_level": "detail"})
        br._base_dir = base
        real_reply, real_delay, real_post = br._reply, br._reply_delay, br._post_group

        async def fast_delay(*a, **kw):
            return True

        br._reply_delay = fast_delay
        try:
            # 避让：_reply 预写的 assistant 记忆被回滚
            content = "互斥测试一句"

            async def busy_reply(appid, botdir, key, who, incoming, images=None, extra_sys=""):
                br._remember_many(botdir, key, [("assistant", "没发出去的话", "")])
                await asyncio.sleep(0.01)
                br._speech_mark(br._session_key(content), "otherbot", "别家", "x")
                return "没发出去的话"

            br._reply = busy_reply
            out = asyncio.run(br._group_send(
                "bRoll", bd, FakeMsg("m1", content, gid="GR1"), "GR1", "", content))
            rows = br._memory(bd).get("gGR1") or []
            check("26a 群级互斥避让时回滚已预写的记忆",
                  out == "" and not any(r[0] == "assistant" for r in rows), rows)

            # 发送失败：同样回滚
            async def fail_post(*a, **kw):
                return False

            async def write_reply(appid, botdir, key, who, incoming, images=None, extra_sys=""):
                br._remember_many(botdir, key, [("assistant", "发不出去的话", "")])
                return "发不出去的话"

            br._reply, br._post_group = write_reply, fail_post
            out2 = asyncio.run(br._group_send(
                "bRoll", bd, FakeMsg("m2", "发送失败测试", gid="GR2"), "GR2", "", "发送失败测试"))
            rows2 = br._memory(bd).get("gGR2") or []
            check("26b 发送失败回滚 assistant 记忆",
                  out2 == "" and not any(r[0] == "assistant" for r in rows2), rows2)

            # Markdown @ 发送失败 → 纯文本回退不带 ⟦AT0⟧
            plain_sent = []

            async def markdown_reply(appid, botdir, key, who, incoming, images=None, extra_sys=""):
                return "<at>OID_X</at>你好"

            async def risky_post(api, appid, gid, mid, content="", markdown=None, at_names=None):
                if markdown is not None:
                    raise RuntimeError("markdown rejected")
                plain_sent.append(content)
                return True

            br._reply, br._post_group = markdown_reply, risky_post
            msg3 = FakeMsg("m3", "at 回退测试", gid="GR3",
                           mentions=[{"id": "OID_X", "member_openid": "OID_X"}])
            out3 = asyncio.run(br._group_send("bRoll", bd, msg3, "GR3", "", "at 回退测试"))
            check("26c Markdown @ 失败退回纯文本时不露 ⟦AT0⟧",
                  plain_sent and plain_sent[-1] == "你好"
                  and "⟦AT" not in plain_sent[-1],
                  (out3, plain_sent))
        finally:
            br._reply, br._reply_delay, br._post_group = real_reply, real_delay, real_post
    finally:
        br._base_dir = old_base
        shutil.rmtree(tmp, ignore_errors=True)

    test_greeting_midnight()
    test_bounded_tables()


def test_greeting_midnight():
    tmp, base = fresh_base()
    bot = os.path.join(base, "bGreet")
    os.makedirs(bot, exist_ok=True)
    try:
        write_json(os.path.join(base, "llm.json"), {"log_level": "detail"})
        write_json(os.path.join(bot, "owner.json"),
                   {"user_openid": "OWN1", "member_openid": "OWN1"})
        slot = {"name": "深夜", "at": "23:50", "window_min": 240, "lines": ["晚安"]}
        write_json(os.path.join(bot, "greetings.json"),
                   {"preset": False, "enabled": True,
                    "targets": {"owner": True, "groups": False}, "slots": [slot]})
        date_s = "2026-10-30"
        plan = None
        appid = ""
        for i in range(60):
            appid = "bg%02d" % i
            p = br._slot_plan(bot, date_s, slot, appid)[0]
            if time.localtime(p).tm_mday == 31:
                plan = p
                break
        day0 = time.mktime((2026, 10, 30, 23, 50, 0, 0, 0, -1))
        check("26d 跨午夜窗口的触发时刻落在次日凌晨（不再 %1440 折回当天 00:xx）",
              plan is not None and plan >= day0
              and time.localtime(plan).tm_mday == 31,
              time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(plan or 0)))

        sent = []

        class Api(object):
            async def post_c2c_message(self, **kw):
                sent.append(kw)

        class Client(object):
            def __init__(self):
                self.api = Api()

        client = Client()
        got1 = asyncio.run(br._maybe_greet(client, appid, bot, now=plan + 1))
        got2 = asyncio.run(br._maybe_greet(client, appid, bot, now=plan + 2))
        marked = br._greet_sent(bot, date_s)
        check("26e 跨午夜只发一次（按前一天的逻辑日期去重）",
              got1 == "深夜" and got2 == "" and len(sent) == 1
              and ("深夜|owner" in marked),
              (got1, got2, len(sent), sorted(marked)))
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def test_bounded_tables():
    print("[26] 常驻表有界 / 共享缓存只读")
    tmp, base = fresh_base()
    bd = os.path.join(base, "bTbl")
    os.makedirs(bd, exist_ok=True)
    try:
        br._sticker_cmd_state["last"].clear()
        br._sticker_cmd_state["warned"].clear()
        for i in range(600):
            br._sticker_cmd_gate("gS", "oid%d" % i)
        check("26f _sticker_cmd_state 有界（≤512）",
              len(br._sticker_cmd_state["last"]) <= 512
              and len(br._sticker_cmd_state["warned"]) <= 512,
              (len(br._sticker_cmd_state["last"]), len(br._sticker_cmd_state["warned"])))

        for i in range(400):
            br._gate_rate("bT", "gT%d" % i)
        check("26g _rate / _intent 有界（≤256）",
              len(br._rate) <= 256 and len(br._intent) <= 256,
              (len(br._rate), len(br._intent)))

        br._GM_ROLE_MISS.clear()
        old = time.time() - 1000
        for i in range(600):
            br._GM_ROLE_MISS[("gOld", "O%d" % i)] = old
        real_gm_call = br._gm_call

        async def fail_call(*a, **kw):
            return False, None, False, {"code": ""}

        br._gm_call = fail_call
        try:
            asyncio.run(br._gm_role_of_member(None, "bT", bd, "gNow", "OIDNEW"))
        finally:
            br._gm_call = real_gm_call
        check("26h _GM_ROLE_MISS 过期项被裁、表有界（≤512）",
              ("gNow", "OIDNEW") in br._GM_ROLE_MISS and len(br._GM_ROLE_MISS) <= 512,
              len(br._GM_ROLE_MISS))

        real_log = br.log
        br.log = lambda *a, **kw: None
        try:
            br._stale_seen.clear()
            for i in range(600):
                br._stale("bStale", i)
        finally:
            br.log = real_log
        check("26i _stale_seen 有界（≤512）", len(br._stale_seen) <= 512, len(br._stale_seen))

        # _gm_members_note 不得就地改共享缓存对象
        gid = "gMembers"
        write_json(br._gm_members_path(bd, gid), {"A": ["A", "甲", "member"]})
        br._json_cache_drop(br._gm_members_path(bd, gid))
        cached = br._gm_members_load(bd, gid)
        br._gm_members_note(bd, gid, "B", "乙", "member")
        check("26j _gm_members_note 不修改 _load_json_cached 的共享对象",
              cached is not None and "B" not in cached, list(cached.keys()))

        # 删掉的 bot：_arc_db 关闭 sqlite fd
        bd2 = os.path.join(base, "bGone")
        os.makedirs(bd2, exist_ok=True)
        info = br._arc_connect(bd2)
        if info is not None:
            shutil.rmtree(bd2, ignore_errors=True)
            br._arc_daily()
            check("26k 已删除的 bot 会从 _arc_db 移除并关闭连接", bd2 not in br._arc_db,
                  list(br._arc_db.keys()))
        else:
            check("26k 已删除的 bot 会从 _arc_db 移除并关闭连接", False, "sqlite 不可用")
        br._arc_db.pop(bd, None)
    finally:
        for k in list(br._arc_db.keys()):
            if str(k).startswith(tmp):
                info = br._arc_db.pop(k)
                try:
                    info["conn"].close()
                except Exception:
                    pass
        shutil.rmtree(tmp, ignore_errors=True)


class _JsonResp(object):
    def __init__(self, obj):
        self.b = json.dumps(obj).encode("utf-8")

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False

    def read(self, n=None):
        return self.b[:n] if n else self.b


# ── 第三批尾巴：WBI 缓存 / 视频预算 / LLM 错误 JSON / GIF 上限 /
#    _arc_lock 不跨 SQLite I/O / _turn_collect 日志出锁 / 内存凭据 / 识图用量 ──
def test_tail_fixes():
    print("[tail] 视频/LLM/GIF/存档锁/内存凭据/识图用量")

    # ① WBI 签名：同一个 cookie 缓存 nav 的 wbi_img，不再每个视频都打一次
    nav_calls = []
    real_vj = br._video_json

    def fake_vj(url, appid="", headers=None):
        if br._VIDEO_NAV_API in url:
            nav_calls.append(url)
            return {"code": 0, "data": {"wbi_img": {
                "img_url": "https://i0.hdslb.com/bfs/wbi/" + "a" * 32 + ".png",
                "sub_url": "https://i0.hdslb.com/bfs/wbi/" + "b" * 32 + ".png"}}}
        return {}

    with br._video_lock:
        br._wbi_cache.clear()
    br._video_json = fake_vj
    try:
        q1 = br._wbi_sign({"bvid": "BV1xx"}, "SESSDATA=wbi", "bW")
        q2 = br._wbi_sign({"bvid": "BV1yy"}, "SESSDATA=wbi", "bW")
        first = len(nav_calls)
        with br._video_lock:
            ck = list(br._wbi_cache.keys())[0]
            ts, mx = br._wbi_cache[ck]
            br._wbi_cache[ck] = (ts - br._WBI_TTL - 1, mx)
        br._wbi_sign({"bvid": "BV1xx"}, "SESSDATA=wbi", "bW")
        second = len(nav_calls)
    finally:
        br._video_json = real_vj
        with br._video_lock:
            br._wbi_cache.clear()
    check("T1a 同一 cookie 两次 _wbi_sign 只打一次 nav，签名仍带 w_rid/wts",
          first == 1 and bool(q1) and bool(q2) and "w_rid=" in q2 and "wts=" in q2,
          (first, q1, q2))
    check("T1b WBI 缓存过期后会重新取 nav", second == 2, second)

    # ② _video_points 受 12 秒视频预算约束：超时不再为后段字幕调模型
    tmp, base = fresh_base()
    bd = os.path.join(base, "bVp")
    os.makedirs(bd, exist_ok=True)
    old_base = br._base_dir
    old_llm = dict(br._llm)
    old_llm_fn = br._call_llm_sync
    old_deadline = getattr(br._video_budget, "deadline", 0.0)
    try:
        write_json(os.path.join(base, "llm.json"), {
            "api": "http://127.0.0.1:1/chat/completions", "key": "test-key",
            "model": "m", "summary_model": "sm", "web_search_enabled": False})
        br._base_dir = base
        br.set_llm("", "", "")
        calls = {"n": 0}

        def fake_sum(*a, **kw):
            calls["n"] += 1
            return "要点"

        br._call_llm_sync = fake_sum
        br._video_budget.deadline = time.time() - 1
        out_over = br._video_points("bVp", ["段一", "段二"])
        n_over = calls["n"]
        br._video_budget.deadline = time.time() + 60
        out_ok = br._video_points("bVp", ["段一", "段二"])
        n_ok = calls["n"]
        check("T2a 视频预算耗尽 → 后段字幕不再调摘要模型",
              out_over == [] and n_over == 0, (out_over, n_over))
        check("T2b 预算内照常逐段摘要", n_ok == 2 and len(out_ok) == 2, (n_ok, out_ok))
    finally:
        br._call_llm_sync = old_llm_fn
        br._video_budget.deadline = old_deadline
        br._llm.update(old_llm)
        br._base_dir = old_base
        shutil.rmtree(tmp, ignore_errors=True)

    # ③ _call_llm_sync：HTTP 200 但返回错误 JSON → 友好 RuntimeError（不是 KeyError）
    tmp, base = fresh_base()
    bd = os.path.join(base, "bErrJson")
    os.makedirs(bd, exist_ok=True)
    old_base = br._base_dir
    old_http = br._http_open
    old_llm = dict(br._llm)
    tok_ua = br._usage_appid.set("bErrJson")
    try:
        write_json(os.path.join(base, "llm.json"), {
            "api": "http://127.0.0.1:1/chat/completions", "key": "test-key",
            "model": "m", "web_search_enabled": False})
        write_json(os.path.join(bd, "balance.json"), {"ts": time.time()})
        br._base_dir = base
        br.set_llm("", "", "")
        conf = br._conf_for("reply")
        msgs = [{"role": "user", "content": "hi"}]
        got = []
        for body in (
            {"error": {"message": "Invalid API key sk-err9988776655", "type": "invalid"}},
            {"code": 12345, "message": "no choices here"},
            [1, 2, 3],
        ):
            br._http_open = lambda req, timeout=None, _b=body: _JsonResp(_b)
            try:
                br._call_llm_sync(conf, msgs)
                got.append(("", ""))
            except Exception as e:
                got.append((type(e).__name__, str(e)))
        check("T3a HTTP 200 错误 JSON → RuntimeError 且带上游原因",
              all(t == "RuntimeError" for t, _ in got)
              and "模型接口返回错误" in got[0][1] and "Invalid API key" in got[0][1],
              got)
        check("T3b 错误文本里的 Key 已脱敏",
              "sk-err9988776655" not in got[0][1], got[0][1])
        check("T3c 缺 choices 的普通 JSON / 非对象 JSON 也是友好报错",
              "no choices here" in got[1][1] and "JSON 对象" in got[2][1],
              got[1:])
    finally:
        br._http_open = old_http
        br._usage_appid.reset(tok_ua)
        br._llm.update(old_llm)
        br._base_dir = old_base
        shutil.rmtree(tmp, ignore_errors=True)

    # ④ 纯 Python GIF 兜底：4M 像素上限，超限在解码前就拒绝
    import struct

    def _gif(w, h, fw=0, fh=0):
        out = (b"GIF89a" + struct.pack("<HHBBB", w, h, 0x80, 0, 0)
               + b"\x00\x00\x00\xff\xff\xff")
        if fw:
            out += b"\x2c" + struct.pack("<HHHHB", 0, 0, fw, fh, 0) + b"\x02\x00"
        return out

    seen_need = []
    real_lzw = br._gif_lzw_decode
    br._gif_lzw_decode = lambda raw, mc, need: (seen_need.append(need), b"")[1]
    try:
        over_s = br._gif_first_frame_to_png(_gif(2001, 2001, 8, 8))
        over_f = br._gif_first_frame_to_png(_gif(8, 8, 2001, 2001))
        under_s = br._gif_first_frame_to_png(_gif(2000, 2000, 8, 8))
        under_f = br._gif_first_frame_to_png(_gif(8, 8, 2000, 2000))
    finally:
        br._gif_lzw_decode = real_lzw
    check("T4a 画布或帧超过 4M 像素（旧上限 16M）→ 解码前直接拒绝",
          over_s is None and over_f is None and len(seen_need) == 2,
          (over_s, over_f, seen_need))
    check("T4b 4M 像素以内照常进入 LZW 解码",
          seen_need == [64, 4000000] and under_s is None and under_f is None,
          seen_need)

    # ⑤ bili_cookie / search_auth 内存接口 + 读盘回退
    tmp, base = fresh_base()
    with open(os.path.join(tmp, "bili_cookie.txt"), "w", encoding="utf-8") as f:
        f.write("SESSDATA=DISK")
    old_base = br._base_dir
    old_llm = dict(br._llm)
    try:
        br.set_bili_cookie(None)
        disk_ck = br._bili_cookie(base)
        br.set_bili_cookie("SESSDATA=MEM")
        mem_ck = br._bili_cookie(base)
        br.set_bili_cookie("")
        out_ck = br._bili_cookie(base)
        check("T5a bili_cookie 内存覆盖 / 未设置读盘回退 / 空串=登出",
              disk_ck == "SESSDATA=DISK" and mem_ck == "SESSDATA=MEM" and out_ck == "",
              (disk_ck, mem_ck, out_ck))

        write_json(os.path.join(base, "llm.json"), {
            "api": "http://127.0.0.1:1/chat/completions", "key": "test-key",
            "model": "m", "search_provider": "custom", "search_base": "http://x/s",
            "search_auth": "header:X-Disk=1"})
        br._base_dir = base
        br.set_llm("", "", "")
        br.set_search_auth(None)
        disk_auth = br._llm_conf(base)["search_auth"]
        br.set_search_auth("header:X-Mem=2")
        mem_conf = br._llm_conf(base)
        hdr = br._search_headers(mem_conf)
        check("T5b search_auth 内存覆盖 + 未设置读盘回退",
              disk_auth == "header:X-Disk=1" and mem_conf["search_auth"] == "header:X-Mem=2"
              and hdr.get("X-Mem") == "2" and "X-Disk" not in hdr,
              (disk_auth, mem_conf["search_auth"],
               {k: v for k, v in hdr.items() if k.startswith("X-")}))
    finally:
        br.set_bili_cookie(None)
        br.set_search_auth(None)
        br._llm.update(old_llm)
        br._base_dir = old_base
        shutil.rmtree(tmp, ignore_errors=True)

    # ⑥ _turn_collect 的 log() 不得在 _turn_lock 内（log 里还有 _log_file_lock 与文件 I/O）
    tmp, base = fresh_base()
    old_base = br._base_dir
    br._base_dir = base
    real_log = br.log
    seen_lock = []

    async def _scenario():
        bkey = ("bTurn", "gT", "sT")
        batch = {"first_ts": time.monotonic(), "last_ts": time.monotonic(),
                 "items": [{"body": "a", "text": "a"}], "ev": asyncio.Event(),
                 "loop": asyncio.get_running_loop(), "done": False}
        br._turn_batches[bkey] = batch

        def spy(*a, **kw):
            got = br._turn_lock.acquire(blocking=False)
            seen_lock.append(got)
            if got:
                br._turn_lock.release()
            return real_log(*a, **kw)

        br.log = spy
        try:
            items, owner = await br._turn_collect(
                "bTurn", "gT", "sT", {"body": "b", "text": "b", "message": "b"}, {})
        finally:
            br.log = real_log
            br._turn_batches.pop(bkey, None)
        return items, owner

    try:
        items, owner = asyncio.run(_scenario())
    finally:
        br.log = real_log
        br._base_dir = old_base
        shutil.rmtree(tmp, ignore_errors=True)
    check("T6 _turn_collect 调 log() 时 _turn_lock 是空闲的",
          items == [] and owner is False and seen_lock and seen_lock[0] is True,
          (items, owner, seen_lock))

    # ⑦ _arc_lock 只护内存账本：SQLite I/O 期间它必须可被别的线程拿到
    tmp, base = fresh_base()
    old_base = br._base_dir
    br._base_dir = base

    def _held_during(fn):
        entered, release = threading.Event(), threading.Event()
        box = {"err": None}

        def gate():
            entered.set()
            release.wait(5.0)

        def run():
            try:
                fn(gate)
            except BaseException as e:
                box["err"] = repr(e)

        th = threading.Thread(target=run, daemon=True)
        th.start()
        if not entered.wait(5.0):
            release.set()
            th.join(2.0)
            return None, box["err"] or "gate 未触发"
        held = not br._arc_lock.acquire(timeout=0.25)
        if not held:
            br._arc_lock.release()
        release.set()
        th.join(5.0)
        return held, box["err"]

    class _GateConn(object):
        def __init__(self, conn, gate_if):
            self._c, self._gate_if = conn, gate_if
            self._gate = None
            self._fired = False

        def execute(self, sql, *a, **kw):
            if not self._fired and self._gate_if(str(sql)):
                self._fired = True
                self._gate()
            return self._c.execute(sql, *a, **kw)

        def commit(self):
            return self._c.commit()

        def rollback(self):
            return self._c.rollback()

        def close(self):
            return self._c.close()

        def __getattr__(self, name):
            return getattr(self._c, name)

    try:
        with br._arc_lock:
            del br._arc_buf[:]
        d1 = os.path.join(base, "bArcLock")
        os.makedirs(d1, exist_ok=True)
        info = br._arc_connect(d1)
        if info is None:
            check("T7a 存档 SQLite I/O 不持 _arc_lock", False, "sqlite 不可用")
        else:
            real_conn = info["conn"]
            g1 = _GateConn(real_conn, lambda s: "DELETE" in s.upper())
            info["conn"] = g1
            held1, err1 = _held_during(
                lambda gate: (setattr(g1, "_gate", gate), br._arc_trim(d1))[1])
            info["conn"] = real_conn

            br._arc_put(d1, "group", "g1", "u1", "hello lock scope")
            br._arc_flush(force=True)
            g2 = _GateConn(real_conn, lambda s: s.strip().upper().startswith("SELECT"))
            info["conn"] = g2
            held2, err2 = _held_during(
                lambda gate: (setattr(g2, "_gate", gate), br.archive_search(d1, "hello", "group", "g1"))[1])
            info["conn"] = real_conn

            g3 = _GateConn(real_conn, lambda s: "VACUUM" in s.upper())
            info["conn"] = g3
            held3, err3 = _held_during(
                lambda gate: (setattr(g3, "_gate", gate), br.archive_clear(d1))[1])
            info["conn"] = real_conn
            check("T7a _arc_trim / archive_search / archive_clear(VACUUM) 期间 _arc_lock 空闲",
                  held1 is False and held2 is False and held3 is False,
                  (held1, held2, held3, err1, err2, err3))

        d2 = os.path.join(base, "bArcBoot")
        os.makedirs(d2, exist_ok=True)
        real_probe = br._arc_probe_fts5
        entered, release = threading.Event(), threading.Event()

        def probe_gate(conn):
            entered.set()
            release.wait(5.0)
            return real_probe(conn)

        br._arc_probe_fts5 = probe_gate
        box = {}

        def run_boot():
            try:
                box["info"] = br._arc_connect(d2)
            except BaseException as e:
                box["err"] = repr(e)

        th = threading.Thread(target=run_boot, daemon=True)
        th.start()
        ok_entered = entered.wait(5.0)
        held4 = None
        if ok_entered:
            held4 = not br._arc_lock.acquire(timeout=0.25)
            if not held4:
                br._arc_lock.release()
        release.set()
        th.join(5.0)
        br._arc_probe_fts5 = real_probe
        check("T7b _arc_connect 的建库 / FTS 初始化不持 _arc_lock",
              ok_entered and held4 is False and "info" in box,
              (ok_entered, held4, box.get("err")))
    finally:
        for k in [k for k in list(br._arc_db.keys()) if str(k).startswith(tmp)]:
            inf = br._arc_db.pop(k, None)
            if inf is not None:
                try:
                    inf["conn"].close()
                except Exception:
                    pass
        br._base_dir = old_base
        shutil.rmtree(tmp, ignore_errors=True)

    # ⑧ _describe_image 的用量记进 usage.json 的 vision 槽位
    tmp, base = fresh_base()
    bd = os.path.join(base, "bVis")
    os.makedirs(bd, exist_ok=True)
    old_base = br._base_dir
    old_http = br._http_open
    old_llm = dict(br._llm)
    tok_ua = br._usage_appid.set("bVis")
    try:
        write_json(os.path.join(base, "llm.json"), {
            "api": "http://127.0.0.1:1/chat/completions", "key": "test-key",
            "model": "m", "vision_model": "vm", "web_search_enabled": False})
        write_json(os.path.join(bd, "balance.json"), {"ts": time.time()})
        br._base_dir = base
        br.set_llm("", "", "")
        conf = br._conf_for("vision")
        br._http_open = lambda req, timeout=None: _JsonResp({
            "choices": [{"message": {"content": "一只猫"}}],
            "usage": {"prompt_tokens": 11, "completion_tokens": 7}})
        desc = br._describe_image(conf, "data:image/png;base64,AAAA", "bVis", "x.png", 10)
        used = {}
        try:
            with open(os.path.join(bd, "usage.json"), encoding="utf-8") as f:
                used = json.load(f)
        except Exception:
            pass
        slot = (used.get(br._day_str()) or {}).get("vision") or {}
        check("T8 _describe_image 记入 usage.json 的 vision 槽位",
              desc == "一只猫" and slot.get("calls") == 1 and slot.get("in") == 11
              and slot.get("out") == 7, (desc, used))
    finally:
        br._http_open = old_http
        br._usage_appid.reset(tok_ua)
        br._llm.update(old_llm)
        br._base_dir = old_base
        shutil.rmtree(tmp, ignore_errors=True)


def main():
    test_redaction()
    test_http_safety()
    test_idx_and_compress()
    test_power_and_io()
    test_group_send_and_tables()
    test_tail_fixes()
    bad = [r for r in RESULTS if not r[1]]
    print("")
    print("通过 %d / %d" % (len(RESULTS) - len(bad), len(RESULTS)))
    for r in bad:
        print("  FAIL " + r[0] + " :: " + str(r[2]))
    return 1 if bad else 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    finally:
        pass
