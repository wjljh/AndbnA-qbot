# -*- coding: utf-8 -*-
"""视频（Python 侧）：链接识别 / B 站字幕与保底 / 抖音分享文案 / 开关 / 缓存 / 注入。

直接 import 真模块 app/src/main/python/bot_runner.py，只打桩两个点：
  · br._video_open  —— 整条抓取链路唯一的网络出口（重定向也走它）
  · br._call_llm_sync —— 摘要槽位与主回复
不联网、不装 app、不连 QQ、不碰 /sdcard：

    cd andbna-app && python3 tests/test_video_watch.py

覆盖：
  1) 链接识别：BV / av / b23.tv / douyin.com/video / v.douyin.com；多个链接按出现顺序
     只取前 2 个；没有链接 / 普通英文单词不误伤
  1b) 链接种类（第 12 节）：网页长链 BV+query / m 站 / av 链 / 番剧 ep+ss / list 页 /
     b23.tv + bili2233 + bili22 + bili33 + bili100 短链族 / v.douyin.com /
     douyin.com/video / iesdouyin 分享页；反例：evil-bilibili.com、bilibili.com.cn、
     bilibili.com.evil.io、普通网页、纯文本
  2) b23.tv 短链跟随重定向拿 BV；同一视频 30 分钟内第二次不再重抓（命中缓存）
  3) 抖音分享文案解析（作者 / 标题 / 话题；缺字段不崩）
  4) 开关：全局 video_watch 默认 false；per-bot true 覆盖全局；null 跟随全局；
     改完文件下一次调用立刻生效（mtime 热读）
  5) 字幕：前 6000 字直入 + 余下按 4000 字分段调摘要（3 段 = 3 次）；
     超过 6 段只压 6 段并记日志截断；无字幕时退回标题 + 标签 + 简介
  6) 失败一律优雅：网络异常 / -412 都只给模型一句「只能凭标题猜」，异常不抛进对话
  7) cookie：走 WBI 端点（w_rid 签名），且任何日志都不出现 cookie 内容
  8) 注入原文：system 里有「本条消息带视频，可用信息如下：」+ 事实块 + 禁止声称看过的规则句
  9) 没叫本 bot 的消息带着链接 → 零请求（打个桩就能断言）；@ 了本 bot 才会真的去抓
  10) 番剧（第 13 节）：ep 号 / ss 号识别；只取番名 + 剧集名（view/tag/player 零请求）；
     接口 -404 / 抛异常 → 降级成「链接 + 番剧名取不到」；短链落到番剧页也认；
     10 分钟缓存；Referer 按域名族（B 站 / 抖音 / 其它）三档
"""
import asyncio
import json
import os
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "app", "src", "main", "python"))

import bot_runner as br  # noqa: E402

REAL_OPEN = br._video_open      # reset() 之后 br._video_open 被打桩，这里留住真的那个

APPID = "botA"
GID = "group_openid_vid"
UOID = "USER_openid_vid"
TMP = tempfile.mkdtemp(prefix="video_test_")
BASE = os.path.join(TMP, "localbot")            # = filesDir/localbot
BOT = os.path.join(BASE, APPID)
COOKIE = os.path.join(TMP, "bili_cookie.txt")   # = <filesDir>/bili_cookie.txt
BV = "BV1xx411c7mD"
RESULTS = []


def check(name, ok, detail=""):
    RESULTS.append((name, bool(ok), str(detail)))
    print(("PASS " if ok else "FAIL ") + name + (("   " + str(detail)) if detail else ""))


# ── 打桩：网络出口 / 模型 / 消息 ─────────────────────────────

NET = {"routes": [], "calls": []}
MODEL = {"out": "", "calls": [], "main": [], "sum": 0}


def route(sub, payload, final=""):
    """URL 里含 sub 就命中：payload 为 dict → JSON 正文；Exception → 抛出；final = 重定向终点。"""
    NET["routes"].append((sub, payload, final))


def fake_open(url, headers=None, timeout=8.0):
    s = str(url)
    NET["calls"].append(s)
    for sub, payload, final in NET["routes"]:
        if sub in s:
            if isinstance(payload, Exception):
                raise payload
            body = payload if isinstance(payload, bytes) else json.dumps(
                payload, ensure_ascii=False).encode("utf-8")
            return (final or s), body
    raise IOError("no route: " + s)


def fake_llm(conf, messages, max_tokens=400, temperature=0.9):
    MODEL["calls"].append(messages)
    head = (messages[0].get("content") or "") if messages else ""
    if head.startswith(br._VIDEO_SUM_PROMPT[:12]):
        MODEL["sum"] += 1
        return "要点%d" % MODEL["sum"]
    MODEL["main"].append(messages)
    return MODEL["out"] or "看了一下"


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
        self.sent.append(kw)


API = FakeApi()


class FakeMsg(object):
    def __init__(self, mid, text, oid=UOID, mentions=None, gid=GID):
        self.id = mid
        self.content = text
        self.group_openid = gid
        self.author = FakeAuthor(oid)
        self.mentions = mentions or []
        self.raw = {}
        self._api = API


def at_mentions():
    return [{"bot": True, "id": APPID, "is_you": True, "member_openid": APPID,
             "member_role": "member", "scope": "single", "username": "我"}]


def write_json(path, obj):
    d = os.path.dirname(path)
    if d and not os.path.isdir(d):
        os.makedirs(d)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(obj, f, ensure_ascii=False)
    return path


def write_llm(**over):
    conf = {"api": "http://127.0.0.1:9/chat/completions", "key": "test-key",
            "model": "deepseek-chat", "web_search_enabled": False,
            "log_level": "detail", "reply_delay_min_ms": 0, "reply_delay_max_ms": 0}
    conf.update(over)
    return write_json(os.path.join(BASE, "llm.json"), conf)


def write_override(obj):
    return write_json(os.path.join(BOT, "video_watch.json"), obj)


def drop(path):
    try:
        os.remove(path)
    except OSError:
        pass


def reset():
    br._base_dir = BASE
    br._video_open = fake_open
    br._call_llm_sync = fake_llm
    del br._state["log"][:]
    br._video_cache.clear()
    br._video_conf_cache.clear()
    br._dedup.clear()
    br._seen_set.clear()
    del br._seen_ids[:]
    br._register_self_id(APPID, APPID)
    NET["routes"][:] = []
    NET["calls"][:] = []
    MODEL["calls"][:] = []
    MODEL["main"][:] = []
    MODEL["sum"] = 0
    MODEL["out"] = ""
    API.sent[:] = []
    drop(COOKIE)
    drop(os.path.join(BOT, "video_watch.json"))


def logs():
    return list(br._state["log"])


def has(sub):
    return any(sub in x for x in logs())


def errors():
    return [x for x in logs() if "] 错误 · " in x]


def bili_routes(bvid=BV, cid="111", sub=True, tag_rows=None, subtitle="第一句话"):
    route("/x/web-interface/view?bvid=" + bvid,
          {"code": 0, "data": {"title": "测试视频", "cid": int(cid), "tname": "生活",
                               "desc": "这是一段简介", "owner": {"name": "UP主A"},
                               "duration": 125}})
    route("/x/tag/archive/tags?bvid=" + bvid,
          {"code": 0, "data": tag_rows if tag_rows is not None
           else [{"tag_name": "日常"}, {"tag_name": "美食"}]})
    if sub:
        route("/x/player/v2?bvid=%s&cid=%s" % (bvid, cid),
              {"code": 0, "data": {"subtitle": {"subtitles": [
                  {"lan": "zh-CN", "subtitle_url": "//aisubtitle.example/x.json"}]}}})
        route("aisubtitle.example/x.json",
              {"body": [{"from": 0.0, "to": 1.0, "content": subtitle},
                        {"from": 1.0, "to": 2.0, "content": "第二句话"}]})


def hits(sub):
    return [c for c in NET["calls"] if sub in c]


class FakeResp(object):
    """只给真 _video_open 用的最小响应：拿 header 不拿正文。"""

    def __init__(self, url):
        self.url = url

    def __enter__(self):
        return self

    def __exit__(self, *a):
        return False

    def geturl(self):
        return self.url

    def read(self):
        return b"{}"


def referer_of(url):
    """跑一遍**真的** _video_open（只把 urllib 出口换掉）→ 实际发出去的 Referer。"""
    import urllib.request
    cap = {}
    real = urllib.request.urlopen

    def fake_urlopen(req, timeout=None):
        cap.update(dict(req.header_items()))
        return FakeResp(url)

    urllib.request.urlopen = fake_urlopen
    try:
        REAL_OPEN(url)
    finally:
        urllib.request.urlopen = real
    return cap.get("Referer", "")


def pgc_ep(ep="321808", season="某科学的超电磁炮T", index="3", name="第 3 话 标题"):
    route("/pgc/view/web/season?ep_id=" + ep, {"code": 0, "result": {
        "title": season, "season_title": season,
        "episodes": [{"ep_id": int(ep), "id": int(ep), "title": index,
                      "long_title": name, "bvid": BV}]}})


def pgc_ss(ss="28747", season="银魂"):
    route("/pgc/view/web/season?season_id=" + ss, {"code": 0, "result": {
        "title": season, "season_title": season,
        "episodes": [{"ep_id": 1, "title": "1", "long_title": "甲"},
                     {"ep_id": 2, "title": "2", "long_title": "乙"}]}})


def main():
    # ── 1. 链接识别 ────────────────────────────────────────
    L = br._video_links
    got = L("这视频 BV1xx411c7mD 笑死")
    check("1a BV 号", got and got[0].get("bvid") == BV, got)
    got = L("看看 https://b23.tv/AbC123 这个")
    check("1b b23.tv 短链", got and got[0].get("kind") == "bili"
          and got[0].get("short") == "https://b23.tv/AbC123", got)
    got = L("老物 av170001 了")
    check("1c av 号", got and got[0].get("aid") == "170001", got)
    got = L("https://www.douyin.com/video/7300000000000000000")
    check("1d douyin.com/video", got and got[0].get("vid") == "7300000000000000000", got)
    got = L("复制打开抖音 https://v.douyin.com/iRxYFxxx/ 看看")
    check("1e v.douyin.com 短链", got and got[0].get("short") == "https://v.douyin.com/iRxYFxxx",
          got)
    got = L("BV1xx411c7mD av170001 https://v.douyin.com/abc12/ BV1yy411c7mE")
    check("1f 多个链接按出现顺序只取前 2 个",
          [x.get("bvid") or x.get("aid") for x in got] == [BV, "170001"], got)
    check("1g 没有链接 → 空", L("今天天气不错，中午吃什么") == [])
    check("1h 普通英文不误伤", L("have av 之后再 i love it") == [])

    # ── 2. b23 跳转 + 30 分钟缓存 ─────────────────────────
    reset()
    write_llm(video_watch=True)
    bili_routes()
    route("b23.tv/AbC123", b"", final="https://www.bilibili.com/video/%s/" % BV)
    blk = br._video_bili(APPID, BOT, {"kind": "bili", "short": "https://b23.tv/AbC123"})
    check("2a b23 跳转后按 BV 取到标题", "测试视频" in blk, blk[:60])
    before = len(hits("/x/web-interface/view"))
    blk2 = br._video_bili(APPID, BOT, {"kind": "bili", "short": "https://b23.tv/AbC123"})
    check("2b 30 分钟内第二次命中缓存（不再请求 view）",
          len(hits("/x/web-interface/view")) == before and has("命中缓存")
          and blk2 == blk, "view 请求 %d 次" % len(hits("/x/web-interface/view")))
    br._video_cache["bvid=" + BV] = (0.0, blk)      # 把时间戳拨到 30 分钟之前
    br._video_bili(APPID, BOT, {"kind": "bili", "bvid": BV})
    check("2c 过期后重新抓", len(hits("/x/web-interface/view")) == before + 1)

    # ── 3. 抖音分享文案 ───────────────────────────────────
    reset()
    TXT = ("7.32 复制打开抖音，看看【小李的作品】今天做了道菜 #美食 #家常菜 "
           "https://v.douyin.com/iRxYFxxx/")
    info = br._douyin_parse(TXT)
    check("3a 作者/标题/话题", info["author"] == "小李"
          and info["title"] == "今天做了道菜"
          and info["topics"] == ["美食", "家常菜"], info)
    blk = br._video_douyin({"kind": "douyin", "short": "https://v.douyin.com/iRxYFxxx/"}, TXT)
    check("3b 事实块 + 没有字幕那句话",
          "【视频】抖音 · 作者：小李" in blk and "抖音没有字幕，只能看分享文案" in blk, blk)
    info2 = br._douyin_parse("https://v.douyin.com/onlylink/")
    check("3c 只有链接：字段全空但不崩",
          info2 == {"author": "", "title": "", "topics": []}, info2)
    blk2 = br._video_douyin({"kind": "douyin", "short": "https://v.douyin.com/onlylink/"},
                            "https://v.douyin.com/onlylink/")
    check("3d 只有链接 → 只能凭链接猜", "只能凭链接猜" in blk2, blk2)
    check("3e 抖音不联网", not NET["calls"], NET["calls"])

    # ── 4. 开关 ──────────────────────────────────────────
    reset()
    write_llm()                                     # 没有 video_watch
    check("4a 缺项 = 默认关", br._video_enabled(BOT) is False, br._video_conf(BOT))
    bili_routes()
    check("4b 关着时 _video_block 返回空且零请求",
          br._video_block(APPID, BOT, "看 " + BV) == "" and not NET["calls"],
          NET["calls"])
    write_llm(video_watch=False)
    check("4c 显式 false = 关", br._video_enabled(BOT) is False)
    write_override({"enabled": True})
    conf = br._video_conf(BOT)
    blk = br._video_block(APPID, BOT, "看 " + BV)
    check("4d per-bot true 覆盖全局 false",
          conf["enabled"] and conf["src"] == "bot 覆盖" and "测试视频" in blk, conf)
    write_override({"enabled": None})
    conf = br._video_conf(BOT)
    check("4e null 跟随全局（false）", conf["enabled"] is False and conf["src"] == "全局", conf)
    write_llm(video_watch=True)
    conf = br._video_conf(BOT)
    check("4f 全局 true + 覆盖 null → 开", conf["enabled"] is True and conf["src"] == "全局", conf)
    write_override({"enabled": False})
    conf = br._video_conf(BOT)
    check("4g per-bot false 覆盖全局 true", conf["enabled"] is False
          and conf["src"] == "bot 覆盖", conf)

    # ── 5. 字幕 6000 截断 + 分段摘要（含 6 段上限）───────────
    reset()
    write_llm(video_watch=True)
    sub = "甲" * 6000 + "乙" * 12000                 # 剩 12000 → 3 段
    blk = br._video_sub_block(APPID, sub)
    check("5a 前 6000 字直入、标题写死 6000",
          "【字幕（前 6000 字）】" + "甲" * 6000 in blk, blk[:40])
    check("5b 3 段 = 3 次摘要调用", MODEL["sum"] == 3, MODEL["sum"])
    check("5c 要点都在块里", "- 要点1" in blk and "- 要点3" in blk, blk[-80:])
    reset()
    write_llm(video_watch=True)
    blk2 = br._video_sub_block(APPID, "甲" * 6000 + "乙" * 4000 * 9)
    check("5d 最多压 6 段", MODEL["sum"] == 6, MODEL["sum"])
    check("5e 超出的段记日志截断", has("已丢弃"), logs()[-3:])
    reset()
    write_llm(video_watch=True)
    blk3 = br._video_sub_block(APPID, "短字幕一句话")
    check("5f 短字幕不分段、不调摘要",
          MODEL["sum"] == 0 and "短字幕一句话" in blk3, blk3)

    # ── 6. 无字幕 → 标题 + 标签 + 简介保底 ────────────────
    reset()
    write_llm(video_watch=True)
    bili_routes(sub=False)
    blk = br._video_block(APPID, BOT, "看看 " + BV)
    check("6a 无字幕那句话",
          "这个视频没有可用字幕，只能看标题与标签" in blk, blk[:80])
    check("6b 标签一起搜进来了（a / b / c）", "标签：日常 / 美食" in blk, blk.splitlines()[0])
    check("6c 分区 / UP / 时长都在", "UP主A" in blk and "生活" in blk and "2:05" in blk, blk[:80])
    check("6d 没字幕时给简介", "【简介】这是一段简介" in blk, blk[-60:])
    check("6e 无字幕不调摘要模型", MODEL["sum"] == 0)

    # ── 7. 失败一律优雅 ──────────────────────────────────
    reset()
    write_llm(video_watch=True)
    route("/x/web-interface/view", IOError("boom"))
    blk = br._video_block(APPID, BOT, "看看 " + BV)
    check("7a 网络失败 → 只能凭标题猜，不抛异常", "只能凭标题猜" in blk, blk)
    check("7b 失败记「错误」行", bool(errors()), errors()[:1])
    reset()
    write_llm(video_watch=True)
    route("/x/web-interface/view", {"code": -412, "message": "请求被拦截"})
    blk = br._video_block(APPID, BOT, "看看 " + BV)
    check("7c -412 → 同样只给一句话", "只能凭标题猜" in blk and bool(errors()), blk)

    # ── 8. cookie → WBI 端点；cookie 内容不进日志 ──────────
    reset()
    write_llm(video_watch=True)
    with open(COOKIE, "w", encoding="utf-8") as f:
        f.write("SESSDATA=SECRETVALUE123; bili_jct=abc")
    route("/x/web-interface/nav", {"code": 0, "data": {"wbi_img": {
        "img_url": "https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png",
        "sub_url": "https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"}}})
    route("/x/web-interface/view?bvid=" + BV,
          {"code": 0, "data": {"title": "登录可见", "cid": 222, "tname": "科技",
                               "desc": "", "owner": {"name": "UP主B"}, "duration": 61}})
    route("/x/tag/archive/tags", {"code": 0, "data": []})
    route("/x/player/wbi/v2", {"code": 0, "data": {"subtitle": {"subtitles": [
        {"lan": "zh-CN", "subtitle_url": "//aisubtitle.example/w.json"}]}}})
    route("aisubtitle.example/w.json", {"body": [{"content": "带登录态的字幕"}]})
    blk = br._video_block(APPID, BOT, "看看 " + BV)
    check("8a 走 WBI 端点取到字幕", "带登录态的字幕" in blk, blk[-60:])
    check("8b 签名参数 w_rid/wts 在 query 里",
          any("/x/player/wbi/v2" in c and "w_rid=" in c and "wts=" in c for c in NET["calls"]),
          hits("/x/player/wbi/v2"))
    check("8c 任何日志都不出现 cookie 内容",
          "SECRETVALUE123" not in "".join(logs()), len(logs()))

    # ── 9. 注入原文（_reply 里拼进 system）──────────────────
    reset()
    write_llm(video_watch=True)
    bili_routes()
    MODEL["out"] = "看着挺有意思"
    asyncio.run(br._reply(APPID, BOT, "g" + GID, "小明", "这个 BV1xx411c7mD 你看了吗"))
    sys_all = [m["content"] for m in (MODEL["main"][0] if MODEL["main"] else [])
               if m.get("role") == "system"]
    frag = [m for m in sys_all if m.startswith("本条消息带视频")]
    check("9a system 里有「本条消息带视频，可用信息如下：」", bool(frag), [m[:20] for m in sys_all])
    check("9b 事实块进上下文", bool(frag) and "【视频】B站 · 测试视频" in frag[0], frag[:1])
    check("9c 规则句：不许声称看过画面 / 听过声音",
          bool(frag) and "不许声称看过画面或听过声音" in frag[0], frag[:1])
    if frag:
        print("── 注入的 system 片段原文 ──")
        print(frag[0])

    # ── 10. 没叫本 bot → 零请求；@ 了才抓 ──────────────────
    reset()
    write_llm(video_watch=True)
    bili_routes()
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("m_no1", "看这个 " + BV + " 太搞笑了"),
                                 "群消息(新事件)"))
    check("10a 未叫本 bot：零请求", not NET["calls"], NET["calls"])
    check("10b 未叫本 bot：跳过且不回复",
          not API.sent and has("未 @ 本 bot"), logs()[-2:])
    # 对照组：同样一条消息，但 @ 了本 bot → 真的去抓
    asyncio.run(br._handle_group(APPID, BOT, FakeMsg("m_at1", "看这个 " + BV + " 太搞笑了",
                                                     mentions=at_mentions()), "群@"))
    check("10c @ 了本 bot → 抓视频并回复",
          bool(hits("/x/web-interface/view")) and bool(API.sent),
          "view=%d sent=%d" % (len(hits("/x/web-interface/view")), len(API.sent)))

    # ── 11. 一条消息两个链接按顺序处理 ─────────────────────
    reset()
    write_llm(video_watch=True)
    bili_routes()
    route("/x/web-interface/view?bvid=BV1yy411c7mE",
          {"code": 0, "data": {"title": "第二条视频", "cid": 333, "tname": "音乐",
                               "desc": "", "owner": {"name": "UP主C"}, "duration": 8}})
    route("/x/tag/archive/tags?bvid=BV1yy411c7mE", {"code": 0, "data": []})
    blk = br._video_block(APPID, BOT, "BV1xx411c7mD 和 BV1yy411c7mE 都不错")
    order = [blk.index("测试视频"), blk.index("第二条视频")] if "第二条视频" in blk else []
    check("11a 两个链接都取、按出现顺序", len(order) == 2 and order[0] < order[1], order)

    # ── 12. 链接种类（域名族 + 路径规则，不是白名单死枚举）────
    def one(text):
        g = L(text)
        return g[0] if g else {}

    it = one("【大肥鱼你真的是串麻了】 https://www.bilibili.com/video/BV17dy2z4E5f/"
             "?share_source=copy_web&vd_source=bdbad1e62e5ff3597b121ce93d368da6")
    check("12a 网页长链 BV + query（share_source/vd_source 不搅局）",
          it.get("bvid") == "BV17dy2z4E5f", it)
    it = one("https://m.bilibili.com/video/" + BV + "?share_source=COPY&t=12")
    check("12b m 站长链", it.get("bvid") == BV, it)
    it = one("https://www.bilibili.com/video/av170001?spm_id_from=333.999")
    check("12c av 号长链", it.get("aid") == "170001", it)
    it = one("https://www.bilibili.com/bangumi/play/ep321808")
    check("12d 番剧 ep 链认成 B 站番剧（带集号）",
          it.get("kind") == "bili" and it.get("ep") == "321808", it)
    it = one("https://www.bilibili.com/list/watchlater?bvid=" + BV + "&oid=111")
    check("12e list 页从 query 抠 BV", it.get("bvid") == BV, it)
    for host in ("b23.tv", "bili2233.cn", "bili22.cn", "bili33.cn", "bili100.cn"):
        it = one("【【奥黛塔&沃雅妮莎】爱派Dancehall…】 https://%s/xNoEjMw" % host)
        check("12f 短链 %s" % host, it.get("kind") == "bili"
              and it.get("short") == "https://%s/xNoEjMw" % host, it)
    check("12g 同一短链带不带 query 只算一个",
          len(L("https://b23.tv/xNoEjMw?share_source=a 和 https://b23.tv/xNoEjMw")) == 1)
    it = one("复制打开抖音 https://v.douyin.com/iRxYFxxx/ 看看")
    check("12h v.douyin.com", it.get("short") == "https://v.douyin.com/iRxYFxxx", it)
    it = one("https://www.douyin.com/video/7300000000000000000?previous_page=app_code_link")
    check("12i douyin.com/video/数字", it.get("vid") == "7300000000000000000", it)
    it = one("https://www.iesdouyin.com/share/video/7300000000000000001/?region=CN&mid=69")
    check("12j iesdouyin 分享页", it.get("vid") == "7300000000000000001", it)
    check("12k 反例 evil-bilibili.com", L("https://evil-bilibili.com/video/xNoEjMw") == [])
    check("12l 反例 bilibili.com.cn", L("https://bilibili.com.cn/video/xNoEjMw") == [])
    check("12m 反例 bilibili.com.evil.io",
          L("https://www.bilibili.com.evil.io/video/xNoEjMw") == [])
    check("12n 反例 普通网页", L("https://example.com/post/12345 和 baidu.com") == [])
    check("12o 反例 纯文本", L("今天天气不错，中午吃什么") == [])
    check("12p 蹭名域 + BV 不按 URL 认",
          br._video_family(br._video_host("https://evil-bilibili.com/video/BV1xx411c7mD")) == ""
          and br._video_of_url("https://evil-bilibili.com/video/BV1xx411c7mD") is None)
    check("12q 域名族：等于 / 以 . 结尾才算",
          br._video_family("bilibili.com") == "bili"
          and br._video_family("m.bilibili.com") == "bili"
          and br._video_family("notbilibili.com") == ""
          and br._video_family("b23.tv.evil.io") == ""
          and br._video_family("v.douyin.com") == "douyin"
          and br._video_family("iesdouyin.com") == "douyin"
          and br._video_family("notdouyin.com") == "")
    it = one("看https://b23.tv/AbC123太搞笑了")
    check("12r 链接紧跟中文不吞字", it.get("short") == "https://b23.tv/AbC123", it)
    it = one("（https://bili2233.cn/xNoEjMw）。")
    check("12s 全角标点紧跟不吞字", it.get("short") == "https://bili2233.cn/xNoEjMw", it)
    it = one("看这个 https://b23.tv/AbC123,后面还有")
    check("12t 英文逗号不进路径", it.get("short") == "https://b23.tv/AbC123", it)

    # ── 13. 番剧：只认番名（不抓正片 / 字幕）+ Referer 域名族 ────
    reset()
    write_llm(video_watch=True)
    it = one("https://www.bilibili.com/bangumi/play/ep321808?from=search")
    check("13a ep 链 → 集号（query 不搅局）", it.get("ep") == "321808", it)
    it = one("https://m.bilibili.com/bangumi/play/ss28747")
    check("13b m 站 ss 链 → 季号", it.get("ss") == "28747", it)
    check("13c 同一个 ep 链两次只算一个",
          len(L("https://www.bilibili.com/bangumi/play/ep321808 和 "
                "https://www.bilibili.com/bangumi/play/ep321808?spm=1")) == 1)

    pgc_ep()
    blk = br._video_bili(APPID, BOT, {"kind": "bili", "ep": "321808"})
    check("13d 番剧块：番名 + 第 N 话 + 剧集名 + 链接",
          "【番剧】某科学的超电磁炮T" in blk and "第 3 话" in blk
          and "第 3 话 标题" in blk
          and "https://www.bilibili.com/bangumi/play/ep321808" in blk, blk)
    check("13e 番剧块带「自己搜」提示", "需要设定 / 剧情自己搜" in blk, blk)
    check("13f 番剧不抓正片：view / tags / player 零请求",
          not hits("/x/web-interface/view") and not hits("/x/tag/archive/tags")
          and not hits("/x/player/"), NET["calls"])
    before = len(hits("/pgc/view/web/season"))
    blk2 = br._video_bili(APPID, BOT, {"kind": "bili", "ep": "321808"})
    check("13g 同一个 ep 30 分钟内命中缓存（不再请求 season）",
          len(hits("/pgc/view/web/season")) == before and blk2 == blk
          and has("命中缓存"), NET["calls"])

    reset()
    pgc_ss()
    blk = br._video_bili(APPID, BOT, {"kind": "bili", "ss": "28747"})
    check("13h ss 链：季名 + 共 N 话 + ss 链接",
          "【番剧】银魂" in blk and "共 2 话" in blk
          and "https://www.bilibili.com/bangumi/play/ss28747" in blk, blk)

    reset()
    route("/pgc/view/web/season?ep_id=321808", {"code": -404, "message": "啥都木有"})
    blk = br._video_bili(APPID, BOT, {"kind": "bili", "ep": "321808"})
    check("13i 接口 -404 → 降级成「番剧名取不到」+ 链接，不抛异常",
          "【番剧】番剧名取不到" in blk and "链接 https://www.bilibili.com/bangumi/play/ep321808" in blk
          and "需要设定 / 剧情自己搜" in blk, blk)

    reset()
    route("/pgc/view/web/season?ep_id=321808", IOError("boom"))
    blk = br._video_bili(APPID, BOT, {"kind": "bili", "ep": "321808"})
    check("13j 接口抛异常 → 同样降级（异常不进对话）",
          "番剧名取不到" in blk and "需要设定 / 剧情自己搜" in blk and errors(), blk)

    reset()
    pgc_ep()
    route("b23.tv/Bangumi1", b"", final="https://www.bilibili.com/bangumi/play/ep321808")
    blk = br._video_bili(APPID, BOT, {"kind": "bili", "short": "https://b23.tv/Bangumi1"})
    check("13k 短链落到番剧页也认番名（原短链保留在链接里）",
          "【番剧】某科学的超电磁炮T" in blk and "链接 https://b23.tv/Bangumi1" in blk, blk)

    reset()
    pgc_ep()
    blk = br._video_block(APPID, BOT, "番剧 https://www.bilibili.com/bangumi/play/ep321808")
    check("13l 整块注入：番名进 system，且没抓 view",
          "本条消息带视频" in blk and "某科学的超电磁炮T" in blk
          and not hits("/x/web-interface/view"), blk[:80])

    reset()
    check("13m Referer 域名族：B 站族含 bili2233/b23",
          br._video_referer("https://www.bilibili.com/video/" + BV) == br._VIDEO_REFERER
          and br._video_referer("https://bili2233.cn/xNoEjMw") == br._VIDEO_REFERER
          and br._video_referer("https://b23.tv/AbC123") == br._VIDEO_REFERER,
          br._video_referer("https://bili2233.cn/xNoEjMw"))
    check("13n Referer 域名族：抖音族 / 其它不带",
          br._video_referer("https://v.douyin.com/iRxYFxxx/") == br._VIDEO_DY_REFERER
          and br._video_referer("https://cdn.example/x.json") == ""
          and br._video_referer("https://evil-bilibili.com/video/x") == "")
    got = {"bili": referer_of("https://bili2233.cn/xNoEjMw"),
           "b23": referer_of("https://b23.tv/AbC123"),
           "dy": referer_of("https://v.douyin.com/iRxYFxxx/"),
           "ext": referer_of("https://cdn.example/x.json")}
    check("13o 真发出去的 Referer 三档分明",
          got["bili"] == br._VIDEO_REFERER and got["b23"] == br._VIDEO_REFERER
          and got["dy"] == br._VIDEO_DY_REFERER and got["ext"] == "", got)

    print("")
    bad = [n for n, ok, _d in RESULTS if not ok]
    print("==== 视频（Python 侧）：%d/%d 通过 ====" % (len(RESULTS) - len(bad), len(RESULTS)))
    for n in bad:
        print("  FAILED: " + n)
    return 0 if not bad else 1


if __name__ == "__main__":
    sys.exit(main())
