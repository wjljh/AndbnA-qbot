# -*- coding: utf-8 -*-
"""表情包自识别（Python 侧）：索引缓存 / 命中注入 / 未命中 / 失败兜底 / 边界。

直接 import 真模块 app/src/main/python/bot_runner.py，全部虚拟文件与打桩，
不真下载、不调真模型、不装 app、不碰 /sdcard：

    cd andbna-app && python3 tests/test_sticker_selfid.py

覆盖：
  1) 命中：群聊与私聊收到匹配自己表情库的图片 → system 出现事实句；不跳过识图；不重复下载
  2) 未命中：图片字节不在表情库 → system 不出现事实句，识图照常
  3) 多图：第 2 张命中 / 多张同时命中
  4) 边界：频道（c 开头）不生效；语音/文件附件不触发；关闭发表情开关仍可自识别
  5) 失败兜底：库为空 / 下载返回 None / 下载抛异常 / 摘要异常 / 非法 data_url → 不崩、照常回复、不出现事实句
  6) 缓存：库未变时第二次判定不重复哈希；新增单张或修改单张时只哈希变动文件（计数打桩验证）
"""
import asyncio
import base64
import json
import os
import shutil
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "app", "src", "main", "python"))

import bot_runner as br  # noqa: E402

APPID = "botSelfId"
GID = "group_openid_selfid"
UOID = "USER_openid_selfid"
TMP = tempfile.mkdtemp(prefix="sticker_selfid_test_")
BASE = os.path.join(TMP, "localbot")
BOT = os.path.join(BASE, APPID)
STK = os.path.join(BOT, "stickers")

PNG_1 = b"\x89PNG\r\n\x1a\n" + b"sticker-one-bytes" * 32
PNG_2 = b"\x89PNG\r\n\x1a\n" + b"sticker-two-bytes" * 32
PNG_3 = b"\x89PNG\r\n\x1a\n" + b"sticker-three-bytes" * 32
PNG_OTHER = b"\x89PNG\r\n\x1a\n" + b"completely-different-photo" * 32

RESULTS = []


def check(name, ok, detail=""):
    RESULTS.append((name, bool(ok), str(detail)))
    print(("PASS " if ok else "FAIL ") + name + (("   " + str(detail)) if detail else ""))


def data_url_of(raw, mime="image/png"):
    return "data:%s;base64,%s" % (mime, base64.b64encode(raw).decode("ascii"))


def write_llm(**overrides):
    os.makedirs(BASE, exist_ok=True)
    cfg = {
        "api": "http://127.0.0.1:9/v1/chat/completions",
        "key": "sk-test",
        "model": "test-model",
        "web_search_enabled": False,
        "sticker_enabled": True,
        "multi_reply_enabled": False,
    }
    cfg.update(overrides)
    with open(os.path.join(BASE, "llm.json"), "w", encoding="utf-8") as f:
        json.dump(cfg, f, ensure_ascii=False)


def write_img(name, raw):
    os.makedirs(STK, exist_ok=True)
    p = os.path.join(STK, name)
    with open(p, "wb") as f:
        f.write(raw)
    return p


def write_lib(items):
    os.makedirs(STK, exist_ok=True)
    with open(os.path.join(STK, "library.json"), "w", encoding="utf-8") as f:
        json.dump({"items": items}, f, ensure_ascii=False)


def clear_lib():
    if os.path.isdir(STK):
        shutil.rmtree(STK, ignore_errors=True)
    br._sticker_lib_cache.clear()
    br._sticker_digest_cache.clear()


STATE = {
    "systems": [],
    "users": [],
    "dl_calls": [],
    "vision_calls": [],
    "dl_map": {},          # url -> bytes | None | Exception | ("raw", str_data_url)
    "vision_out": "一只翻白眼的猫",
    "llm_out": "哈哈这不是我自己的表情包吗",
}


def reset_state():
    STATE["systems"].clear()
    STATE["users"].clear()
    STATE["dl_calls"].clear()
    STATE["vision_calls"].clear()
    STATE["dl_map"].clear()
    STATE["vision_out"] = "一只翻白眼的猫"
    STATE["llm_out"] = "哈哈这不是我自己的表情包吗"
    br._sticker_lib_cache.clear()
    br._sticker_digest_cache.clear()
    br._sticker_conf_cache.clear()
    for k in br._sticker_state:
        br._sticker_state[k].clear()
    mem_file = os.path.join(BOT, "memory.json")
    if os.path.exists(mem_file):
        os.remove(mem_file)


def fake_llm(conf, messages, max_tokens=400, temperature=0.9):
    # 事实块作为独立 system 消息注入，汇总全部 system 消息供定位断言。
    STATE["systems"].append("\n\n".join(m["content"] for m in messages if m.get("role") == "system"))
    STATE["users"].append(messages[-1]["content"])
    return STATE["llm_out"]


def fake_image_data_url(url, appid="", filename=""):
    STATE["dl_calls"].append(url)
    v = STATE["dl_map"].get(url, None)
    if isinstance(v, Exception):
        raise v
    if v is None:
        return None
    if isinstance(v, tuple) and v[0] == "raw":
        return (v[1], 123, filename or "图片")
    return (data_url_of(v), len(v), filename or "图片")


def fake_describe_image(conf, data_url, appid="", name="图片", nbytes=0):
    STATE["vision_calls"].append((name, nbytes))
    return STATE["vision_out"]


def run_reply(key, text="", images=None):
    return asyncio.run(br._reply(APPID, BOT, key, "小明", text, images=images))


def setup_two_stickers():
    clear_lib()
    write_img("s1.png", PNG_1)
    write_img("s2.png", PNG_2)
    write_lib([
        {"id": "s1", "file": "s1.png", "desc": "无语的翻白眼", "tags": ["无语"]},
        {"id": "s2", "file": "s2.png", "desc": "开心比心", "tags": ["比心"]},
    ])


# ── 1 · 命中：群聊 / 私聊 / 不跳过识图 / 不重复下载 ───────────

def test_hit():
    print("[1] 命中：群聊 & 私聊 & 不跳过识图 & 复用下载")
    reset_state()
    setup_two_stickers()
    url1 = "https://fake.qq/s1.png"
    STATE["dl_map"][url1] = PNG_1

    out = run_reply("g" + GID, "", images=[{"url": url1, "filename": "fwd.png", "content_type": "image/png"}])
    sys_txt = STATE["systems"][-1] if STATE["systems"] else ""
    usr_txt = STATE["users"][-1] if STATE["users"] else ""
    expected_fact = "对方发的这张图是你自己的表情包（id=s1，描述=无语的翻白眼），是被人转发了，不是新图。"
    check("1a 群聊命中 → system 含完整事实句", expected_fact in sys_txt, sys_txt[-160:])
    check("1b 命中时不跳过识图 → 视觉模型照常被调用且描述进上下文",
          len(STATE["vision_calls"]) == 1 and "（图里是：一只翻白眼的猫）" in usr_txt,
          (STATE["vision_calls"], usr_txt))
    check("1c 同图只下载一次（自识别与识图复用下载结果）",
          STATE["dl_calls"] == [url1], STATE["dl_calls"])
    check("1d 回复正常产出", bool(out), out)

    # 私聊命中 + 识图失败时事实句仍给到
    reset_state()
    setup_two_stickers()
    url2 = "https://fake.qq/s2.png"
    STATE["dl_map"][url2] = PNG_2
    STATE["vision_out"] = ""  # 模拟纯文本模型不支持识图
    out2 = run_reply("p" + UOID, "看这个", images=[{"url": url2, "filename": "s2.png", "content_type": "image/png"}])
    sys2 = STATE["systems"][-1] if STATE["systems"] else ""
    check("1e 私聊命中（即使识图失败）→ system 仍含 s2 事实句",
          "对方发的这张图是你自己的表情包（id=s2，描述=开心比心），是被人转发了，不是新图。" in sys2
          and bool(out2), sys2[-160:])


# ── 2 · 未命中 & 多图 ────────────────────────────────────────

def test_miss_and_multi():
    print("[2] 未命中 & 多图命中")
    reset_state()
    setup_two_stickers()
    url_other = "https://fake.qq/other.png"
    STATE["dl_map"][url_other] = PNG_OTHER

    out = run_reply("g" + GID, "看看这张", images=[{"url": url_other, "filename": "cat.png", "content_type": "image/png"}])
    sys_txt = STATE["systems"][-1] if STATE["systems"] else ""
    usr_txt = STATE["users"][-1] if STATE["users"] else ""
    check("2a 未命中 → system 不出现表情包自识别事实句",
          "是你自己的表情包" not in sys_txt and "被人转发了" not in sys_txt, sys_txt[-120:])
    check("2b 未命中 → 识图照常、只下载一次、回复正常",
          len(STATE["vision_calls"]) == 1 and STATE["dl_calls"] == [url_other]
          and "（图里是：一只翻白眼的猫）" in usr_txt and bool(out),
          (STATE["dl_calls"], STATE["vision_calls"]))

    # 多图：第 1 张不是，第 2 张命中 s2
    reset_state()
    setup_two_stickers()
    u1, u2 = "https://fake.qq/a.png", "https://fake.qq/b.png"
    STATE["dl_map"][u1] = PNG_OTHER
    STATE["dl_map"][u2] = PNG_2
    run_reply("g" + GID, "", images=[
        {"url": u1, "filename": "a.png", "content_type": "image/png"},
        {"url": u2, "filename": "b.png", "content_type": "image/png"},
    ])
    sys_m = STATE["systems"][-1] if STATE["systems"] else ""
    check("2c 多图第 2 张命中 → system 含 s2 事实句且第 1 张不重复下载",
          "id=s2，描述=开心比心" in sys_m and STATE["dl_calls"] == [u1, u2],
          (STATE["dl_calls"], sys_m[-120:]))

    # 多图：两张同时命中 s1 和 s2
    reset_state()
    setup_two_stickers()
    STATE["dl_map"][u1] = PNG_1
    STATE["dl_map"][u2] = PNG_2
    run_reply("g" + GID, "", images=[
        {"url": u1, "filename": "a.png", "content_type": "image/png"},
        {"url": u2, "filename": "b.png", "content_type": "image/png"},
    ])
    sys_m2 = STATE["systems"][-1] if STATE["systems"] else ""
    check("2d 多图两张均命中 → system 同时列出 s1 和 s2",
          "id=s1，描述=无语的翻白眼" in sys_m2 and "id=s2，描述=开心比心" in sys_m2
          and "被人转发了" in sys_m2, sys_m2[-160:])


# ── 3 · 边界：频道 / 非图片附件 / 关发表情开关 ────────────────

def test_boundaries():
    print("[3] 边界：频道不涉及 / 语音文件不管 / 关发表情开关仍可自识别")
    reset_state()
    setup_two_stickers()
    url1 = "https://fake.qq/ch.png"
    STATE["dl_map"][url1] = PNG_1
    run_reply("c123456", "", images=[{"url": url1, "filename": "ch.png", "content_type": "image/png"}])
    sys_ch = STATE["systems"][-1] if STATE["systems"] else ""
    check("3a 频道（key=c...）不做自识别 → system 无该事实句",
          "是你自己的表情包" not in sys_ch, sys_ch[-120:])

    # 语音 / 文件附件（直接经 _attachments_of 与 _sticker_self_identify 双重验证）
    msg_voice = {"attachments": [
        {"url": "https://fake.qq/v.amr", "filename": "v.amr", "content_type": "audio/amr"},
        {"url": "https://fake.qq/doc.pdf", "filename": "doc.pdf", "content_type": "application/pdf"},
    ]}
    check("3b _attachments_of 过滤语音和文件", br._attachments_of(msg_voice) == [], br._attachments_of(msg_voice))
    STATE["dl_calls"].clear()
    fact_non_img = asyncio.run(br._sticker_self_identify(APPID, BOT, msg_voice["attachments"]))
    check("3c _sticker_self_identify 遇非图片附件直接忽略、不下载",
          fact_non_img == "" and STATE["dl_calls"] == [], (fact_non_img, STATE["dl_calls"]))

    # 关闭 sticker_enabled（不主动发表情），但有人转发自己的表情包仍应识别出来
    reset_state()
    write_llm(sticker_enabled=False)
    setup_two_stickers()
    STATE["dl_map"][url1] = PNG_1
    run_reply("g" + GID, "", images=[{"url": url1, "filename": "s1.png", "content_type": "image/png"}])
    sys_off = STATE["systems"][-1] if STATE["systems"] else ""
    check("3d sticker_enabled=False 时仍能自识别",
          "对方发的这张图是你自己的表情包（id=s1，描述=无语的翻白眼）" in sys_off, sys_off[-140:])
    write_llm(sticker_enabled=True)


# ── 4 · 失败兜底：空库 / 下载失败 / 异常 / 摘要异常 ──────────

def test_fallbacks():
    print("[4] 失败兜底：空库 / 下载失败 / 下载抛异常 / 摘要异常 / 非法 data_url")
    # 4a 库为空
    reset_state()
    clear_lib()
    u = "https://fake.qq/any.png"
    STATE["dl_map"][u] = PNG_1
    out = run_reply("g" + GID, "图来了", images=[{"url": u, "filename": "a.png", "content_type": "image/png"}])
    sys_e = STATE["systems"][-1] if STATE["systems"] else ""
    check("4a 库为空 → 不崩、不出现事实句、正常回复",
          bool(out) and "是你自己的表情包" not in sys_e, (out, sys_e[-100:]))

    # 4b 下载失败（返回 None，如超 10MB 或超时）
    reset_state()
    setup_two_stickers()
    STATE["dl_map"][u] = None
    out = run_reply("g" + GID, "图来了", images=[{"url": u, "filename": "a.png", "content_type": "image/png"}])
    sys_f = STATE["systems"][-1] if STATE["systems"] else ""
    check("4b 下载返回 None → 不崩、不出现事实句、不重复下载、正常回复",
          bool(out) and "是你自己的表情包" not in sys_f and STATE["dl_calls"] == [u],
          (out, STATE["dl_calls"]))

    # 4c 下载直接抛异常
    reset_state()
    setup_two_stickers()
    STATE["dl_map"][u] = RuntimeError("network boom")
    out = run_reply("g" + GID, "图来了", images=[{"url": u, "filename": "a.png", "content_type": "image/png"}])
    sys_ex = STATE["systems"][-1] if STATE["systems"] else ""
    check("4c 下载抛异常 → 兜底不崩、不出现事实句、正常回复",
          bool(out) and "是你自己的表情包" not in sys_ex, out)

    # 4d 非法 data_url（无法 base64 还原）
    reset_state()
    setup_two_stickers()
    STATE["dl_map"][u] = ("raw", "not-a-valid-data-url")
    out = run_reply("g" + GID, "图来了", images=[{"url": u, "filename": "a.png", "content_type": "image/png"}])
    sys_bad = STATE["systems"][-1] if STATE["systems"] else ""
    check("4d 非法 data_url → 兜底不崩、不出现事实句、正常回复",
          bool(out) and "是你自己的表情包" not in sys_bad, out)

    # 4e 摘要计算抛异常
    reset_state()
    setup_two_stickers()
    STATE["dl_map"][u] = PNG_1
    orig_bytes_dig = br._sticker_bytes_digest
    try:
        def boom_digest(_data):
            raise ValueError("hash broken")
        br._sticker_bytes_digest = boom_digest
        out = run_reply("g" + GID, "图来了", images=[{"url": u, "filename": "a.png", "content_type": "image/png"}])
    finally:
        br._sticker_bytes_digest = orig_bytes_dig
    sys_dig = STATE["systems"][-1] if STATE["systems"] else ""
    check("4e 摘要计算抛异常 → 兜底不崩、不出现事实句、正常回复",
          bool(out) and "是你自己的表情包" not in sys_dig, out)

    # 4f 建索引期间文件摘要抛异常 → 不崩、当未命中
    reset_state()
    setup_two_stickers()
    STATE["dl_map"][u] = PNG_1
    orig_file_dig = br._sticker_file_digest
    try:
        def boom_file_digest(_path):
            raise OSError("disk read error")
        br._sticker_file_digest = boom_file_digest
        out = run_reply("g" + GID, "图来了", images=[{"url": u, "filename": "a.png", "content_type": "image/png"}])
    finally:
        br._sticker_file_digest = orig_file_dig
    sys_fdig = STATE["systems"][-1] if STATE["systems"] else ""
    check("4f 文件摘要抛异常 → 兜底不崩、不出现事实句、正常回复",
          bool(out) and "是你自己的表情包" not in sys_fdig, out)


# ── 5 · 缓存：计数打桩验证不重复哈希 ─────────────────────────

def test_cache():
    print("[5] 缓存：库未变不重复哈希 / 增量更新只哈希变动文件")
    reset_state()
    setup_two_stickers()
    u = "https://fake.qq/c.png"
    STATE["dl_map"][u] = PNG_1

    hash_calls = []
    orig_file_dig = br._sticker_file_digest

    def counting_file_digest(path):
        hash_calls.append(os.path.basename(path))
        return orig_file_dig(path)

    br._sticker_file_digest = counting_file_digest
    try:
        # 第 1 次判定：库里有 s1、s2，共哈希 2 次
        run_reply("g" + GID, "", images=[{"url": u, "filename": "c.png", "content_type": "image/png"}])
        check("5a 首次构建索引：对库里 2 个文件各哈希 1 次",
              sorted(hash_calls) == ["s1.png", "s2.png"], hash_calls)

        # 第 2 次判定（库与文件都没变）：0 次新增哈希，仍命中
        hash_calls.clear()
        run_reply("g" + GID, "", images=[{"url": u, "filename": "c.png", "content_type": "image/png"}])
        sys2 = STATE["systems"][-1] if STATE["systems"] else ""
        check("5b 库未变第二次判定：不重复哈希（0 次）且照常命中",
              hash_calls == [] and "id=s1，描述=无语的翻白眼" in sys2,
              (hash_calls, sys2[-120:]))

        # 第 3 次：库里新增 s3.png → 只对 s3.png 哈希 1 次，s1/s2 复用旧摘要
        hash_calls.clear()
        write_img("s3.png", PNG_3)
        write_lib([
            {"id": "s1", "file": "s1.png", "desc": "无语的翻白眼", "tags": ["无语"]},
            {"id": "s2", "file": "s2.png", "desc": "开心比心", "tags": ["比心"]},
            {"id": "s3", "file": "s3.png", "desc": "摸摸头", "tags": ["安慰"]},
        ])
        u3 = "https://fake.qq/c3.png"
        STATE["dl_map"][u3] = PNG_3
        run_reply("g" + GID, "", images=[{"url": u3, "filename": "c3.png", "content_type": "image/png"}])
        sys3 = STATE["systems"][-1] if STATE["systems"] else ""
        check("5c 新增 s3.png → 只哈希 s3.png（1 次）且立即命中 s3",
              hash_calls == ["s3.png"] and "id=s3，描述=摸摸头" in sys3,
              (hash_calls, sys3[-120:]))

        # 第 4 次：替换 s1.png 文件内容（大小改变）→ 只重算 s1.png，新内容命中、旧内容不命中
        hash_calls.clear()
        png_1_new = PNG_1 + b"-updated-v2"
        p1 = write_img("s1.png", png_1_new)
        # 显式推进 mtime 避免极快文件系统时间戳相同
        st = os.stat(p1)
        os.utime(p1, ns=(st.st_atime_ns, st.st_mtime_ns + 1_000_000_000))
        u1_new = "https://fake.qq/c1_new.png"
        STATE["dl_map"][u1_new] = png_1_new
        run_reply("g" + GID, "", images=[{"url": u1_new, "filename": "c1.png", "content_type": "image/png"}])
        sys4 = STATE["systems"][-1] if STATE["systems"] else ""
        check("5d 替换 s1.png 内容 → 只重算 s1.png（1 次）且新字节立即命中",
              hash_calls == ["s1.png"] and "id=s1，描述=无语的翻白眼" in sys4,
              (hash_calls, sys4[-120:]))

        # 旧字节不再命中
        hash_calls.clear()
        run_reply("g" + GID, "", images=[{"url": u, "filename": "old.png", "content_type": "image/png"}])
        sys5 = STATE["systems"][-1] if STATE["systems"] else ""
        check("5e 旧 s1.png 字节不再命中且不重算哈希",
              hash_calls == [] and "是你自己的表情包" not in sys5,
              (hash_calls, sys5[-100:]))
    finally:
        br._sticker_file_digest = orig_file_dig


def main():
    os.makedirs(BOT, exist_ok=True)
    with open(os.path.join(BOT, "persona.txt"), "w", encoding="utf-8") as f:
        f.write("你是桑多涅，说话自然简短。")
    br._base_dir = BASE
    write_llm()

    orig_llm = br._call_llm_sync
    orig_dl = br._image_data_url
    orig_desc = br._describe_image
    br._call_llm_sync = fake_llm
    br._image_data_url = fake_image_data_url
    br._describe_image = fake_describe_image
    try:
        test_hit()
        test_miss_and_multi()
        test_boundaries()
        test_fallbacks()
        test_cache()
    finally:
        br._call_llm_sync = orig_llm
        br._image_data_url = orig_dl
        br._describe_image = orig_desc
        shutil.rmtree(TMP, ignore_errors=True)

    bad = [r for r in RESULTS if not r[1]]
    print("\n==== 表情包自识别：%d/%d 通过 ====" % (len(RESULTS) - len(bad), len(RESULTS)))
    for name, _ok, detail in bad:
        print("FAIL %s   %s" % (name, detail))
    return 0 if not bad else 1


if __name__ == "__main__":
    sys.exit(main())
