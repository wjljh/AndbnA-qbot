# -*- coding: utf-8 -*-
"""回归验证：
  ① _build_messages / _reply 不再把当前用户消息发两遍
  ② 热路径缓存（llm.json / own_ids / known_bots / group_admin/_default / persona.txt）+ 改盘即失效
     + _backup_memory 节流 + 紧凑 JSON 单次落盘 + 本地 open() 次数降到个位数
  ③ 识图 / 表情包（_attachments_of / GIF 首帧 / WebP 直传 / 超限降采样 / 失败绝不空串不抛异常）
  ④ local_bot.log 2MB×2 轮转 + _gate_state["spoken"] / _gm_conf_cache 上限淘汰

运行：
    cd andbna-app && python3 tests/test_perf_vision_dedup.py
"""
import asyncio
import builtins
import collections
import io
import json
import os
import shutil
import sys
import tempfile
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "app", "src", "main", "python"))

import bot_runner as br  # noqa: E402

RESULTS = []


def check(name, ok, detail=""):
    RESULTS.append((name, bool(ok), detail))
    mark = "OK  " if ok else "FAIL"
    print("  [%s] %s%s" % (mark, name, ("  <<< " + str(detail)) if not ok and detail else ""))


def write_json_atomic(path, obj):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False)
    os.replace(tmp, path)


def write_text_atomic(path, txt):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(txt)
    os.replace(tmp, path)


def make_animated_gif():
    from PIL import Image
    f1 = Image.new("RGB", (24, 20), (255, 40, 40))
    f2 = Image.new("RGB", (24, 20), (40, 40, 255))
    buf = io.BytesIO()
    f1.save(buf, format="GIF", save_all=True, append_images=[f2], duration=100, loop=0)
    return buf.getvalue()


def make_webp():
    from PIL import Image
    im = Image.new("RGB", (32, 24), (20, 180, 90))
    buf = io.BytesIO()
    im.save(buf, format="WEBP")
    return buf.getvalue()


def make_large_png(size=(900, 900)):
    import random
    from PIL import Image
    rng = random.Random(42)
    raw = bytes(rng.getrandbits(8) for _ in range(size[0] * size[1] * 3))
    im = Image.frombytes("RGB", size, raw)
    buf = io.BytesIO()
    im.save(buf, format="PNG")
    return buf.getvalue()


# ── ① 当前用户消息不重复 ──────────────────────────────────────

def test_dedup_current_user():
    print("[1] 当前用户消息不重复（_build_messages & _reply）")
    tmp = tempfile.mkdtemp(prefix="andbna_t1_")
    try:
        base = os.path.join(tmp, "localbot")
        botdir = os.path.join(base, "bot1")
        os.makedirs(botdir, exist_ok=True)
        write_json_atomic(os.path.join(base, "llm.json"), {
            "api": "https://api.example.com/v1/chat/completions",
            "key": "k", "model": "m", "web_search_enabled": False,
        })
        write_text_atomic(os.path.join(botdir, "persona.txt"), "你是小测。")
        write_text_atomic(os.path.join(botdir, "persona_name.txt"), "小测")
        br._base_dir = base

        # 1a: 记忆里已有本条 user（模拟先 _remember 再 _build_messages）
        key = "gDEDUP1"
        br._remember(botdir, key, "user", "小明：今天吃啥", "小明")
        msgs = br._build_messages(botdir, key, "小明", "今天吃啥")
        hits = [m for m in msgs if m["role"] == "user" and m["content"] == "小明：今天吃啥"]
        check("1a 记忆末条已含当前 user → 只出现一次", len(hits) == 1, len(hits))

        # 1b: 记忆里不含本条（直接调用 _build_messages）
        msgs2 = br._build_messages(botdir, "gFRESH", "小红", "晚安")
        hits2 = [m for m in msgs2 if m["role"] == "user" and m["content"] == "小红：晚安"]
        check("1b 记忆为空直接调用 → 正常出现一次", len(hits2) == 1, len(hits2))

        # 1c: 连续两轮 _reply 端到端，每轮发给模型的当前句只出现一次
        seen_msgs = []
        orig_llm = br._call_llm_sync
        def fake_llm(conf, mlist, max_tokens=400, temperature=0.9):
            seen_msgs.append(list(mlist))
            return "好的收到"
        br._call_llm_sync = fake_llm
        try:
            asyncio.run(br._reply("bot1", botdir, "gE2E", "小明", "第一句话"))
            asyncio.run(br._reply("bot1", botdir, "gE2E", "小明", "第二句话"))
        finally:
            br._call_llm_sync = orig_llm

        c1 = sum(1 for m in seen_msgs[0] if m["role"] == "user" and m["content"] == "小明：第一句话")
        c2 = sum(1 for m in seen_msgs[1] if m["role"] == "user" and m["content"] == "小明：第二句话")
        check("1c _reply 连续两轮当前句各只发一次", c1 == 1 and c2 == 1, (c1, c2))

        # 1d: 记忆里用户连发两次相同内容（无 assistant 间隔），只剔末条那一份
        br._remember(botdir, "gTWICE", "user", "小明：喂", "小明")
        br._remember(botdir, "gTWICE", "user", "小明：喂", "小明")
        msgs_t = br._build_messages(botdir, "gTWICE", "小明", "喂")
        hits_t = [m for m in msgs_t if m["role"] == "user" and m["content"] == "小明：喂"]
        check("1d 真连发两条相同句 → 保留前条+本条共 2 次而非 3 次", len(hits_t) == 2, len(hits_t))
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


# ── ② 热路径缓存 + 失效正确性 + 备份节流 + open 次数 ─────────

def test_hot_path_cache_and_opens():
    print("[2] 热路径缓存、改盘即失效、备份节流与 open 计数")
    tmp = tempfile.mkdtemp(prefix="andbna_t2_")
    try:
        base = os.path.join(tmp, "localbot")
        appid = "1900000002"
        botdir = os.path.join(base, appid)
        os.makedirs(botdir, exist_ok=True)
        llm_path = os.path.join(base, "llm.json")
        write_json_atomic(llm_path, {
            "api": "https://api.example.com/v1/chat/completions",
            "key": "k", "model": "model-v1",
            "web_search_enabled": False, "multi_reply_enabled": True,
            "gate_enabled": False, "reply_delay_min_ms": 0, "reply_delay_max_ms": 0,
        })
        write_text_atomic(os.path.join(botdir, "persona.txt"), "你是初版人格。")
        write_text_atomic(os.path.join(botdir, "persona_name.txt"), "初版")
        write_json_atomic(os.path.join(base, "localbots.json"), [
            {"appid": appid, "name": "初版", "enabled": True}
        ])
        write_json_atomic(os.path.join(botdir, "own_ids.json"), {"ids": ["BOTID_A"]})
        write_json_atomic(os.path.join(botdir, "known_bots.json"), {"bots": ["OTHER_A"]})
        write_json_atomic(os.path.join(botdir, "group_admin", "_default.json"), {
            "welcome": {"enabled": True, "at": True, "text": "旧欢迎语"}
        })

        br._base_dir = base
        br._log_path = os.path.join(base, "local_bot.log")
        br._bots[appid] = {"status": "已上线", "name": "初版", "gen": 1}

        orig_llm = br._call_llm_sync
        orig_wait = br._turn_wait_fn
        br._call_llm_sync = lambda conf, msgs, max_tokens=400, temperature=0.9: "收到"
        async def fast_wait(ev, t): return False
        br._turn_wait_fn = fast_wait

        class FakeAPI:
            async def post_group_message(self, **kw):
                return {"id": "sent_ok"}

        class FakeAuthor:
            member_openid = "USER12345678"
            user_openid = "USER12345678"
            id = "USER12345678"
            bot = False
            username = "测试"

        class FakeMsg:
            def __init__(self, mid, content):
                self.id = mid
                self.content = content
                self.group_openid = "GRP12345678"
                self.author = FakeAuthor()
                self.mentions = [{"id": "BOTID_A", "is_you": True}]
                self.attachments = []
                self.raw = {}
                self._api = FakeAPI()

        try:
            # 预热 2 条（第 1 条建 memory.json，第 2 条完成首次备份后进入稳态节流窗口）
            asyncio.run(br._handle_group(appid, botdir, FakeMsg("M1", "<@!BOTID_A> 预热一"), "群@"))
            asyncio.run(br._handle_group(appid, botdir, FakeMsg("M2", "<@!BOTID_A> 预热二"), "群@"))

            # 2a: 稳态第 3 条：打桩统计 open()
            opens = collections.Counter()
            orig_open = builtins.open
            def counting_open(file, mode="r", *a, **kw):
                p = str(file)
                if p.startswith(tmp):
                    opens[(os.path.relpath(p, tmp), mode)] += 1
                return orig_open(file, mode, *a, **kw)

            builtins.open = counting_open
            try:
                asyncio.run(br._handle_group(appid, botdir, FakeMsg("M3", "<@!BOTID_A> 稳态测试"), "群@"))
            finally:
                builtins.open = orig_open

            total_hg = sum(opens.values())
            read_hg = sum(c for (_, m), c in opens.items() if "r" in m)
            check("2a 稳态单条群回复 open 次数降至个位数（<10）",
                  total_hg < 10 and read_hg == 0, (total_hg, read_hg, dict(opens)))

            # 2b: _reply 单测 open 次数 <= 3
            opens.clear()
            builtins.open = counting_open
            try:
                asyncio.run(br._reply(appid, botdir, "gGRP12345678", "", "单测回复"))
            finally:
                builtins.open = orig_open
            total_rp = sum(opens.values())
            check("2b 稳态 _reply open 次数 <= 3", total_rp <= 3, (total_rp, dict(opens)))
        finally:
            br._call_llm_sync = orig_llm
            br._turn_wait_fn = orig_wait

        # 2c: 紧凑 JSON 落盘（无 indent=1 换行）
        with open(br._memory_path(botdir), encoding="utf-8") as f:
            mem_raw = f.read()
        check("2c memory.json 紧凑落盘（无 indent=1 换行）", "\n" not in mem_raw.strip(), mem_raw[:80])

        # 2d: _backup_memory 节流生效 + force=True 强制生效
        check("2d 节流窗口内重复 _backup_memory 跳过", br._backup_memory(botdir) is False)
        check("2d' force=True 可立即强制备份", br._backup_memory(botdir, force=True) is True)

        # 2e: 缓存失效证明 —— 每个文件改动后必须立刻生效！
        # llm.json
        assert br._llm_conf(base)["model"] == "model-v1"
        assert br._gate_conf(base)["gate_enabled"] is False
        write_json_atomic(llm_path, {
            "api": "https://api.example.com/v1/chat/completions",
            "key": "k", "model": "model-v2",
            "gate_enabled": True, "multi_reply_enabled": False,
        })
        check("2e-1 llm.json 修改后立刻生效",
              br._llm_conf(base)["model"] == "model-v2"
              and br._gate_conf(base)["gate_enabled"] is True
              and br._multi_reply_on(base) is False)

        # own_ids.json
        assert br._own_ids(botdir) == {"BOTID_A"}
        write_json_atomic(os.path.join(botdir, "own_ids.json"), {"ids": ["BOTID_A", "BOTID_B"]})
        check("2e-2 own_ids.json 修改后立刻生效", br._own_ids(botdir) == {"BOTID_A", "BOTID_B"})

        # known_bots.json
        assert br._known_bots(botdir) == {"OTHER_A"}
        write_json_atomic(os.path.join(botdir, "known_bots.json"), {"bots": ["OTHER_A", "OTHER_B"]})
        check("2e-3 known_bots.json 修改后立刻生效", br._known_bots(botdir) == {"OTHER_A", "OTHER_B"})

        # group_admin/_default.json
        assert br.group_admin_conf(botdir, "G_NEW")["welcome"]["text"] == "旧欢迎语"
        write_json_atomic(os.path.join(botdir, "group_admin", "_default.json"), {
            "welcome": {"enabled": True, "at": False, "text": "新欢迎语"}
        })
        c_new = br.group_admin_conf(botdir, "G_NEW")
        check("2e-4 group_admin/_default.json 修改后立刻生效",
              c_new["welcome"]["text"] == "新欢迎语" and c_new["welcome"]["at"] is False, c_new)

        # persona.txt & persona_name.txt
        assert br._persona(botdir) == "你是初版人格。"
        write_text_atomic(os.path.join(botdir, "persona.txt"), "你是新版人格。")
        write_text_atomic(os.path.join(botdir, "persona_name.txt"), "新版")
        check("2e-5 persona.txt / persona_name.txt 修改后立刻生效",
              br._persona(botdir) == "你是新版人格。" and br._persona_name(botdir) == "新版")
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


# ── ③ 图片/表情包识别与失败兜底 ───────────────────────────────

def test_vision_and_stickers():
    print("[3] 图片/表情包识别：_attachments_of / GIF / WebP / 超限降采样 / 失败事实句")

    # 3a: _attachments_of 识别多种表情包/图片形态并过滤音视频与非图文件
    msg_mix = {
        "attachments": [
            {"url": "https://q.test/a.jpg", "filename": "a.jpg", "content_type": "image/jpeg"},
            {"url": "https://q.test/b.gif", "filename": "b.jpg", "content_type": "image/gif"},
            {"url": "https://q.test/c.webp", "filename": "c.webp", "content_type": "image/webp"},
            {"url": "https://q.test/d.bin", "filename": "d.webp", "content_type": "application/octet-stream"},
            {"url": "https://q.test/e.bin", "filename": "e.gif", "content_type": "binary/octet-stream"},
            {"url": "https://q.test/f.png", "filename": "f.png", "content_type": "file"},
            {"url": "//q.test/g.png", "filename": "g.png", "content_type": "sticker"},
            {"url": "multimedia.nt.qq.com.cn/h.png", "filename": "h.png", "content_type": ""},
            # 下面应被过滤
            {"url": "https://q.test/v.mp4", "filename": "v.mp4", "content_type": "video/mp4"},
            {"url": "https://q.test/s.amr", "filename": "s.amr", "content_type": "audio/amr"},
            {"url": "https://q.test/x.7z", "filename": "x.7z", "content_type": "file"},
            {"url": "https://q.test/p.pdf", "filename": "p.pdf", "content_type": "application/pdf"},
            {"url": "https://q.test/m.mp4", "filename": "m.mp4", "content_type": "application/octet-stream"},
        ]
    }
    got = br._attachments_of(msg_mix)
    urls = [x["url"] for x in got]
    check("3a _attachments_of 放行 8 种图/表情并过滤 5 种非图",
          len(got) == 8
          and "https://q.test/g.png" in urls
          and "https://multimedia.nt.qq.com.cn/h.png" in urls
          and all(u not in urls for u in ("https://q.test/v.mp4", "https://q.test/s.amr",
                                          "https://q.test/x.7z", "https://q.test/p.pdf",
                                          "https://q.test/m.mp4")),
          urls)

    # 3a': 嵌套 raw.d.message.attachments 也能取到
    msg_nested = {"raw": {"d": {"message": {"attachments": [
        {"url": "https://q.test/nested.webp", "filename": "n.webp", "content_type": "image/webp"}
    ]}}}}
    check("3a' raw.d.message.attachments 兼容提取",
          len(br._attachments_of(msg_nested)) == 1)

    # 3b: GIF 提取首帧（常规 + 纯 Python 兜底）
    gif_bytes = make_animated_gif()
    out_b, out_m, note, err = br._prepare_vision_image(gif_bytes, ctype="image/jpeg", filename="a.jpg")
    check("3b GIF 魔数优先并提取首帧为 PNG",
          out_b is not None and out_m == "image/png" and out_b[:8] == b"\x89PNG\r\n\x1a\n" and not err,
          (out_m, note, err))

    pure_png = br._gif_first_frame_to_png(gif_bytes)
    check("3b' 纯 Python GIF→PNG 首帧解码器（无 PIL 兜底）有效",
          pure_png is not None and pure_png[:8] == b"\x89PNG\r\n\x1a\n")

    # 3c: WebP ≤10MB 直接原样传
    webp_bytes = make_webp()
    out_w, m_w, note_w, err_w = br._prepare_vision_image(webp_bytes, ctype="application/octet-stream")
    check("3c WebP 魔数识别并原样直传",
          out_w == webp_bytes and m_w == "image/webp" and not err_w, (m_w, note_w, err_w))

    # 3d: 超限大图降采样并说明
    big_png = make_large_png((800, 800))
    assert len(big_png) > 200_000
    out_big, m_big, note_big, err_big = br._prepare_vision_image(
        big_png, ctype="image/png", max_bytes=150_000
    )
    check("3d 超限大图自动降采样为 JPEG ≤ 上限并带说明",
          out_big is not None and len(out_big) <= 150_000 and m_big == "image/jpeg"
          and "降采样" in note_big and not err_big,
          (len(big_png), len(out_big or b""), m_big, note_big, err_big))

    # 3d': 非图片垃圾（HTML 错误页）不再被伪装成 image/jpeg
    out_bad, _m_bad, _n_bad, err_bad = br._prepare_vision_image(b"<html>403 Forbidden</html>", ctype="text/html")
    check("3d' HTML/非图数据拒绝并给明确原因", out_bad is None and bool(err_bad), err_bad)

    # 3e: 识图失败路径 —— 绝不返回空串、绝不抛异常，给明确事实句
    conf = {"api": "https://api.example.com/v1/chat/completions", "key": "k", "model": "m"}
    imgs = [{"url": "https://fake.qq/fail.png", "filename": "fail.png", "content_type": "image/png"}]

    orig_dl = br._image_data_url
    orig_desc = br._describe_image
    try:
        # 下载返回 None
        br._image_data_url = lambda url, appid="", filename="": None
        s1 = asyncio.run(br._vision_suffix("bot1", conf, imgs))
        check("3e-1 下载返回 None → 非空明确事实句", bool(s1) and "没能读到" in s1, s1)

        # 下载直接抛异常
        def boom_dl(url, appid="", filename=""):
            raise RuntimeError("socket reset")
        br._image_data_url = boom_dl
        s2 = asyncio.run(br._vision_suffix("bot1", conf, imgs))
        check("3e-2 下载抛异常 → 不抛异常且给明确事实句", bool(s2) and "没能读到" in s2, s2)

        # 识图返回空串
        br._image_data_url = lambda url, appid="", filename="": ("data:image/png;base64,AAAA", 100, "fail.png")
        br._describe_image = lambda c, d, appid="", name="图片", nbytes=0: ""
        s3 = asyncio.run(br._vision_suffix("bot1", conf, imgs))
        check("3e-3 _describe_image 返回空串 → 非空明确事实句", bool(s3) and "没能读到" in s3, s3)

        # 识图抛异常
        def boom_desc(c, d, appid="", name="图片", nbytes=0):
            raise ValueError("vision boom")
        br._describe_image = boom_desc
        s4 = asyncio.run(br._vision_suffix("bot1", conf, imgs))
        check("3e-4 _describe_image 抛异常 → 不抛异常且给明确事实句", bool(s4) and "没能读到" in s4, s4)

        # 3f: 端到端群聊仅发图（model_in 只有 at_meta）+ 识图失败 → 模型绝不收到空消息
        tmp = tempfile.mkdtemp(prefix="andbna_t3_")
        try:
            base = os.path.join(tmp, "localbot")
            botdir = os.path.join(base, "bot1")
            os.makedirs(botdir, exist_ok=True)
            write_json_atomic(os.path.join(base, "llm.json"), {
                "api": "https://api.example.com/v1/chat/completions",
                "key": "k", "model": "m", "web_search_enabled": False,
            })
            br._base_dir = base
            captured = []
            orig_llm = br._call_llm_sync
            br._call_llm_sync = lambda c, mlist, max_tokens=400, temperature=0.9: (
                captured.append(mlist[-1]["content"]) or "图没加载出来呀"
            )
            br._describe_image = lambda c, d, appid="", name="图片", nbytes=0: ""
            try:
                asyncio.run(br._reply("bot1", botdir, "gIMG1", "", "[作者 小明｜本条 @ 了：你]", images=imgs))
            finally:
                br._call_llm_sync = orig_llm
            check("3f 群聊仅发图且识图失败 → 入参含失败事实句（非空消息）",
                  bool(captured) and "没能读到" in captured[-1], captured)
        finally:
            shutil.rmtree(tmp, ignore_errors=True)
    finally:
        br._image_data_url = orig_dl
        br._describe_image = orig_desc


# ── ④ 日志轮转与缓存封顶 ─────────────────────────────────────

def test_log_rotation_and_cache_caps():
    print("[4] local_bot.log 轮转上限与常驻缓存淘汰上限")
    tmp = tempfile.mkdtemp(prefix="andbna_t4_")
    orig_max = br._LOG_FILE_MAX_BYTES
    orig_lp = br._log_path
    try:
        log_path = os.path.join(tmp, "local_bot.log")
        br._LOG_FILE_MAX_BYTES = 256
        br._log_path = log_path
        for i in range(40):
            br._log_append_file(log_path, "[12-06 00:00:%02d] 系统 · 日志轮转测试行 %02d XXXXXXXXXX" % (i % 60, i))
        files = sorted(os.listdir(tmp))
        sz0 = os.path.getsize(log_path) if os.path.exists(log_path) else 0
        sz1 = os.path.getsize(log_path + ".1") if os.path.exists(log_path + ".1") else 0
        check("4a local_bot.log 轮转最多保留 2 份且每份受限",
              files == ["local_bot.log", "local_bot.log.1"] and sz0 <= 400 and sz1 <= 400,
              (files, sz0, sz1))

        # 4b: _gate_state["spoken"] 淘汰上限
        with br._gate_lock:
            br._gate_state["spoken"].clear()
        cap = br._GATE_SPOKEN_MAX
        for i in range(cap + 80):
            br._speech_mark(("h%d" % i, i), "app1", "bot1", "hi")
        with br._gate_lock:
            n_spoken = len(br._gate_state["spoken"])
            br._gate_state["spoken"].clear()
        check("4b _gate_state['spoken'] 严格受上限封顶", n_spoken <= cap, (n_spoken, cap))

        # 4c: _gm_conf_cache 淘汰上限
        botdir = os.path.join(tmp, "bot_gm")
        gdir = os.path.join(botdir, "group_admin")
        os.makedirs(gdir, exist_ok=True)
        with br._gm_lock:
            br._gm_conf_cache.clear()
        gm_cap = br._GM_CONF_CACHE_MAX
        for i in range(gm_cap + 40):
            write_json_atomic(os.path.join(gdir, "GRP%04d.json" % i), {"enabled": True})
            br.group_admin_conf(botdir, "GRP%04d" % i)
        with br._gm_lock:
            n_gm = len(br._gm_conf_cache)
            br._gm_conf_cache.clear()
        check("4c _gm_conf_cache 严格受上限封顶", n_gm <= gm_cap, (n_gm, gm_cap))
    finally:
        br._LOG_FILE_MAX_BYTES = orig_max
        br._log_path = orig_lp
        shutil.rmtree(tmp, ignore_errors=True)


def main():
    test_dedup_current_user()
    test_hot_path_cache_and_opens()
    test_vision_and_stickers()
    test_log_rotation_and_cache_caps()
    bad = [r for r in RESULTS if not r[1]]
    print("\n==== 性能/识图/去重/封顶：%d/%d 通过 ====" % (len(RESULTS) - len(bad), len(RESULTS)))
    for name, _ok, detail in bad:
        print("FAIL %s  %s" % (name, detail))
    return 0 if not bad else 1


if __name__ == "__main__":
    sys.exit(main())
