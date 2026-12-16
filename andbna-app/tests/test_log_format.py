# -*- coding: utf-8 -*-
"""日志体系：六类 + 两级详细度（simple / detail）。

直接 import 真模块 app/src/main/python/bot_runner.py，stub 掉 client / api，
不装 app、不连 QQ、不联网：

    cd andbna-app && python3 tests/test_log_format.py

覆盖：
  1) 类别严格只有六个，且每行日志的类别都在六个里
  2) simple 不出 detail 技术行；detail 才出（改 llm.json 即时生效，不用重启）
  3) 错误类不受详细度影响：simple 下照样出，且带原因
  4) 「消息」摘要：<@…> 归一化成 @我 / @别人、超 20 字截断加 …
  5) 一条群消息在 simple 下只有 2~3 行（消息 / 判定 / 回复）
"""
import asyncio
import json
import os
import re
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "app", "src", "main", "python"))

import bot_runner as br  # noqa: E402

APPID = "botA_appid"
GROUP = "group_openid_logfmt"
MYID = "MYOWNID123456"
SIX = ("消息", "判定", "回复", "系统", "更新", "错误")
# 重构后归入 detail 的技术行（simple 下一个都不许出现）
DETAIL_MARKS = ("去重键=", "去重：", "请求体字段：", "用量记一笔：", "称呼：",
                "注入称呼：", "总模型候选：", "发言人识别：", "回复清洗：", "余额：")
LINE_RE = re.compile(r"^\[\d\d-\d\d \d\d:\d\d:\d\d\] (?:\[[^\]]+\] )?(%s) · "
                     % "|".join(SIX))

RESULT = []
API = None


def check(name, cond, detail=""):
    RESULT.append((name, bool(cond)))
    print(("  ok   " if cond else "  FAIL ") + name
          + (("  <- " + str(detail)) if (detail and not cond) else ""))


def logs():
    return list(br._state["log"])


def clear():
    del br._state["log"][:]


class FakeAuthor(object):
    def __init__(self, oid):
        self.member_openid = oid
        self.user_openid = oid
        self.id = oid


class FakeApi(object):
    def __init__(self):
        self.sent = []

    async def post_group_message(self, **kw):
        self.sent.append(kw)


class FakeMsg(object):
    def __init__(self, mid, text, author, mentions=None):
        self.id = mid
        self.content = text
        self.group_openid = GROUP
        self.author = author
        self.mentions = mentions or []
        self.raw = {}
        self._api = API


PAD = {"simple": "s", "detail": "dd", "detail!": "ddd"}


def write_level(base, level):
    """改 llm.json 的 log_level。顺带按档位写不同长度的 _pad：simple / detail 两个词
    一样长，而这台机器的 mtime 粒度很粗（同尺寸快速重写可能拿到同一个 mtime_ns），
    让 size 一起变才能稳定验证 mtime + size 缓存确实失效。"""
    with open(os.path.join(base, "llm.json"), "w", encoding="utf-8") as f:
        json.dump({"log_level": level, "_pad": PAD.get(level, level)}, f)


def setup(level="simple"):
    """一套干净的运行态：base 里只有 log_level，模型配置缺省（走本机连通测试文案）。"""
    global API
    tmp = tempfile.mkdtemp(prefix="logfmt_")
    base = os.path.join(tmp, "localbot")       # filesDir/localbot，与线上一致
    botdir = os.path.join(base, APPID)
    os.makedirs(botdir, exist_ok=True)
    write_level(base, level)
    with open(os.path.join(botdir, "persona.txt"), "w", encoding="utf-8") as f:
        f.write("你是惜月。")
    br._base_dir = base
    br._register_self_id(APPID, MYID, None)
    br._seen_set.clear()
    del br._seen_ids[:]
    br._outbox.clear()
    br._rate.clear()
    br._intent.clear()
    br._mute.clear()
    API = FakeApi()
    clear()
    return base, botdir


def run_group(text, mentions=None, mid="m1"):
    """跑一条群消息，只返回这一条产生的日志行。"""
    clear()
    msg = FakeMsg(mid, text, FakeAuthor("7F0E6FB8AA"), mentions or [])
    asyncio.run(br._handle_group(APPID, botdir_global, msg, "群消息(新事件)"))
    return logs()


botdir_global = ""


def write_bots(base, rows):
    """localbots.json 在 filesDir（= base 的上一级）→ _localbots_path 第一个候选。"""
    path = os.path.join(os.path.dirname(base), "localbots.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump(rows, f, ensure_ascii=False)
    return path


# ── 7 · [bot] 显示名字，不是 appid ────────────────────────────
def test_display_name():
    print("[7] [bot] 显示名")
    base, botdir = setup("simple")
    write_bots(base, [{"appid": APPID, "name": "惜月", "enabled": True}])
    br.log("已上线：惜月", cat="系统", appid=APPID)
    line = logs()[-1]
    check("7a 清单里有名字 → [惜月]", "[惜月]" in line and APPID not in line, line)

    # 改名：清单变了，下一条就用新名字（缓存按 mtime/size 失效）
    write_bots(base, [{"appid": APPID, "name": "惜月二号", "enabled": True}])
    br.log("已上线", cat="系统", appid=APPID)
    check("7b 改名后立刻生效（缓存有失效）", "[惜月二号]" in logs()[-1], logs()[-1])

    # 清单里没名字 → 人格名
    with open(os.path.join(botdir, "persona_name.txt"), "w", encoding="utf-8") as f:
        f.write("大肥鱼")
    write_bots(base, [{"appid": APPID, "enabled": True}])
    br.log("已上线", cat="系统", appid=APPID)
    check("7c 清单没名字 → 人格名 [大肥鱼]", "[大肥鱼]" in logs()[-1], logs()[-1])

    # 清单里根本没有这个 appid → 整个 appid（不截断、不编名字）
    br.log("已上线", cat="系统", appid="1905616320")
    check("7d 认不出 → [1905616320]（完整 appid）", "[1905616320]" in logs()[-1], logs()[-1])
    br.log("已上线", cat="系统", appid="1905616320")
    check("7e 也不退化成前 8 位", "[19056163]" not in logs()[-1], logs()[-1])

    # 一条真实链路：消息行的 [bot] 也是名字
    global botdir_global
    botdir_global = botdir
    lines = run_group("在吗", [{"id": MYID}])
    check("7f 真实消息行同样显示名字", lines and lines[0].startswith("[")
          and "] [大肥鱼] 消息 · " in lines[0], lines[:1])


# ── 1 · 类别：严格六个，没有第七个 ─────────────────────────────
def test_cats():
    print("[1] 类别")
    check("1a 只有六类，名字与顺序严格匹配",
          tuple(br.LOG_CATS) == SIX and len(br.LOG_CATS) == 6, br.LOG_CATS)
    check("1b 六类互不重复（没有同义第七类）", len(set(br.LOG_CATS)) == 6, br.LOG_CATS)
    for cat in SIX:
        before = len(logs())
        br.log("冒烟", cat=cat)
        line = logs()[-1]
        check("1c 「%s」写得出且格式对" % cat,
              len(logs()) == before + 1 and LINE_RE.match(line) is not None, line)


# ── 2 · 详细度：simple 不出技术行，detail 才出 ──────────────────
def test_levels():
    print("[2] 详细度")
    global botdir_global
    base, botdir = setup("simple")
    botdir_global = botdir
    br.log("结论行", cat="系统")
    br.log("技术行", cat="系统", lv="detail")
    check("2a simple：结论行照出", any("结论行" in x for x in logs()), logs())
    check("2b simple：detail 技术行不出现", not any("技术行" in x for x in logs()), logs())

    write_level(base, "detail")            # 不重启，下一条就换档
    br.log("技术行", cat="系统", lv="detail")
    check("2c detail：技术行出现", any("技术行" in x for x in logs()), logs())

    write_level(base, "simple")
    clear()
    br.log("技术行", cat="系统", lv="detail")
    check("2d 改回 simple：技术行立刻又不出", not logs(), logs())

    write_level(base, "detail!")
    clear()
    br.log("技术行", cat="系统", lv="detail")
    check("2e 坏值（detail!）当 simple：不出", not logs(), logs())


# ── 3 · 错误类不受详细度影响 ───────────────────────────────────
def test_error():
    print("[3] 错误类")
    setup("simple")
    br.log("发送失败：HTTP 403（forbidden）", cat="错误")
    br.log("回群失败：URLError", cat="错误", lv="detail")
    br.log("判定失败（按不接处理）：RuntimeError", cat="错误")
    got = [x for x in logs() if "错误 · " in x]
    check("3a simple 下错误行照样出（3 条）", len(got) == 3, logs())
    check("3b 错误行带原因（HTTP 码 / 异常名）",
          any("HTTP 403" in x for x in got) and any("URLError" in x for x in got)
          and any("RuntimeError" in x for x in got), got)
    check("3c 错误行也是六类之一", all(LINE_RE.match(x) for x in got), got)


# ── 4 · 消息摘要：@ 归一化 + 截断 ──────────────────────────────
def test_summary():
    print("[4] 消息摘要")
    own = [MYID]
    s = br._msg_summary("你好 <@%s> 还有 <@OTHERID> 呢" % MYID, own)
    check("4a <@自己的id> → @我", "@我" in s and MYID not in s, s)
    check("4b <@别人的id> → @别人", "@别人" in s and "OTHERID" not in s, s)
    long = "一二三四五六七八九十" * 4
    cut = br._msg_summary(long, own)
    check("4c 超过 20 字截断加 …", len(cut) == 21 and cut.endswith("…"), (len(cut), cut))
    check("4d 20 字以内原样（不截断）", br._msg_summary("一二三四五六七八九十一二三四五六七八九十",
                                                       own) == "一二三四五六七八九十一二三四五六七八九十")
    check("4e 换行 / 多空格压成一个空格",
          br._msg_summary("a\n\n b\tc", own) == "a b c", br._msg_summary("a\n\n b\tc", own))
    check("4f 空正文 → (空)", br._msg_summary("", own) == "(空)", br._msg_summary("", own))
    line = br._msg_line("7F0E6FB8", "<@%s> 88 91 E7" % MYID, "@我", own)
    check("4g 消息行：作者 + @ 我 + 摘要", line == "7F0E6FB8 @ 我：@我 88 91 E7", line)
    line2 = br._msg_line("7F0E6FB8", "今天天气不错")
    check("4h 没人 @ 时消息行不带 @ 标记", line2 == "7F0E6FB8：今天天气不错", line2)


# ── 5 · 一条消息的日志行数（simple 2~3 行）───────────────────────
def test_one_message():
    print("[5] 一条消息的行数")
    global botdir_global
    base, botdir = setup("simple")
    botdir_global = botdir
    lines = run_group("他说的是 DeepSeek", [{"id": MYID}])
    check("5a simple：被 @ 的一条消息 2~3 行", 2 <= len(lines) <= 3, lines)
    check("5b 第一行是「消息」：群 + 作者兜底 + @ 我 + 摘要",
          lines and " 消息 · " in lines[0] and "某人(7F0E)" in lines[0]
          and "群 group_op" in lines[0] and "@ 我：" in lines[0], lines[:1])
    check("5c 有「回复」行（发出去什么）",
          any(" 回复 · " in x for x in lines), lines)
    check("5d simple 下没有 detail 技术行",
          not any(m in x for x in lines for m in DETAIL_MARKS), lines)
    check("5e 每条都是六类之一", all(LINE_RE.match(x) for x in lines), lines)

    lines2 = run_group("今天天气不错", mid="m2")
    check("5f 不回的这条：消息 + 判定（≤3 行）", 2 <= len(lines2) <= 3, lines2)
    check("5g 判定行写清为什么不回",
          any(" 判定 · " in x and "跳过" in x for x in lines2), lines2)
    long_lines = run_group("一二三四五六七八九十" * 4, mid="m3")
    body = long_lines[0].partition("：")[2] if long_lines else ""
    check("5h 长正文在消息行里截断到 20 字 + …", body.endswith("…") and len(body) == 21, body)

    # detail：同一条消息多出技术行（去重键 / @ 语义 …）
    write_level(base, "detail")
    clear()
    lines3 = run_group("他说的是 DeepSeek", [{"id": MYID}], mid="m5")
    check("5i detail：同一条消息多出技术行", len(lines3) > len(lines), lines3)
    check("5j detail：出现去重键 / @ 语义技术行",
          any("去重键=" in x for x in lines3) and any("@ 语义" in x for x in lines3), lines3)
    check("5k detail 行也全是六类之一", all(LINE_RE.match(x) for x in lines3), lines3)


# ── 6 · 无 bot 的行不写 [bot] ───────────────────────────────────
def test_no_bot_tag():
    print("[6] [bot] 省略")
    setup("simple")
    br.log("已上线：惜月", cat="系统")
    br.log("发送失败：HTTP 403", cat="错误")
    line = logs()[0]
    check("6a 无 bot 的行省略 [bot]", "]" in line and "[botA" not in line
          and re.match(r"^\[\d\d-\d\d \d\d:\d\d:\d\d\] 系统 · ", line) is not None, line)
    br.log("已上线", cat="系统", appid="ABC123")
    check("6b 有 bot 的行带 [bot]", "[ABC123]" in logs()[-1], logs()[-1])


# ── 8 · 可读性：群名 / 昵称 / 兜底（不留 32 位 openid 与 ROBOT1.0_） ──
def test_readable_names():
    print("[8] 可读性（群名 / 昵称 / 兜底）")
    global botdir_global
    base, botdir = setup("simple")
    botdir_global = botdir
    write_bots(base, [{"appid": APPID, "name": "惜月", "enabled": True}])
    gid = "8EC01109ABCDEF0123456789ABCDEF01"
    oid = "32933F5951E59C1D8899AABBCCDDEEFF"
    with open(os.path.join(botdir, "group_names.json"), "w", encoding="utf-8") as f:
        json.dump({gid: {"name": "安卓搞机", "members": 99, "ts": 1}}, f, ensure_ascii=False)

    # 8a 有群名 + 有昵称 → 消息 / 判定 / 回复都不出现 32 位 openid 或 ROBOT1.0_
    clear()
    author = FakeAuthor(oid)
    author.username = "陆嘉静"
    msg = FakeMsg("ROBOT1.0_deadbeef1234", "今天天气不错", author, [])
    msg.group_openid = gid
    asyncio.run(br._handle_group(APPID, botdir, msg, "群消息(新事件)"))
    got = logs()
    check("8a 消息行带群名「安卓搞机」与昵称「陆嘉静」",
          got and "群「安卓搞机」 陆嘉静：今天天气不错" in got[0], got[:2])
    check("8b 简洁档判定行一句说清，不重复消息/群/昵称，不留 ROBOT1.0_ / 32 位 openid",
          any("判定 · " in x and "未 @ 本 bot" in x and "今天天气不错" not in x for x in got)
          and all("ROBOT1.0_" not in x and oid not in x and gid not in x for x in got), got)

    # 8c 回复行带群名
    clear()
    msg2 = FakeMsg("ROBOT1.0_deadbeef5678", "<@%s> 在吗" % MYID, author, [{"id": MYID}])
    msg2.group_openid = gid
    asyncio.run(br._handle_group(APPID, botdir, msg2, "群@"))
    got2 = logs()
    check("8c 回复行带群「安卓搞机」，不留 ROBOT1.0_",
          any("回复 · 发到群「安卓搞机」：" in x for x in got2)
          and all("ROBOT1.0_" not in x and "\n" not in x for x in got2), got2)

    # 8d 拿不到群名 / 昵称 → 兜底「群 8EC01109」「某人(3293)」，绝不留 32 位 openid
    gid_miss = "99AA1122ABCDEF0123456789ABCDEF01"
    check("8d 群名兜底「群 99AA1122」",
          br._group_label(botdir, gid_miss) == "群 99AA1122",
          br._group_label(botdir, gid_miss))
    check("8e 人名兜底「某人(3293)」",
          br._person_label(botdir, oid) == "某人(3293)",
          br._person_label(botdir, oid))


# ── 9 · 简洁易懂改造：白话 / 100 字上限 / 5 只 bot 去重 / detail 保留 ──
def test_simple_overhaul():
    print("[9] 简洁易懂改造（白话 / 100 字上限 / 多 bot 去重 / detail 保留）")
    base, botdir = setup("simple")
    br._log_dedup.clear()
    log_file = os.path.join(base, "local_bot.log")
    old_log_path = br._log_path
    br._log_path = log_file
    try:
        # 9a 长度上限：简洁档严格 ≤ 100 字且以 … 自然截断；detail 档不截断
        clear()
        long_reason = "最新消息只是感叹消耗，并非明确提问或点名角色，且视频读取方法已有其他机器人回答，本轮确实不需要再重复接话了，这里故意写得很长超过一百字用来验证自然截断。"
        br._gate_log({"action": "skip", "bot": "", "why": long_reason}, APPID)
        s_line = logs()[-1]
        check("9a 简洁档总模型 skip 改白话「不接：」且单行 ≤ 100 字",
              "判定 · 不接：" in s_line and "skip(" not in s_line
              and len(s_line) <= 100 and s_line.endswith("…"), (len(s_line), s_line))

        write_level(base, "detail")
        clear()
        br._gate_log({"action": "skip", "bot": "", "why": long_reason}, APPID)
        d_line = logs()[-1]
        check("9b detail 档保留完整总模型：skip(…) 且不截断",
              "总模型：skip(" in d_line and "验证自然截断" in d_line, d_line)

        # 9c 内部标识安全网：简洁档不出现 ROBOT1.0_ / 32 位 openid / msg_id= / seq= / sha1=
        write_level(base, "simple")
        clear()
        br.log("收到异常 id=ROBOT1.0_abc123｜msg_id=m9｜seq=3｜sha1=abcd｜0123456789ABCDEF0123456789ABCDEF",
               APPID, cat="系统")
        c_line = logs()[-1]
        check("9c 简洁档剔除 ROBOT1.0_ / 32 位 openid / msg_id / seq / sha1",
              all(k not in c_line for k in ("ROBOT1.0_", "msg_id=", "seq=", "sha1=", "0123456789ABCDEF0123456789ABCDEF")),
              c_line)

        # 9d QQ 原生表情标签归一化成 [表情]
        check("9d <faceType=6,faceId=...> 归一化成 [表情]",
              br._msg_summary('<faceType=6,faceId="277",ext="abc"> 哈哈') == "[表情] 哈哈",
              br._msg_summary('<faceType=6,faceId="277",ext="abc"> 哈哈'))

        # 9e 5 只 bot 收到同一条消息 → 简洁档合并成一行并标「5 只 bot 都收到」（内存 + 磁盘一致）
        write_bots(base, [
            {"appid": "b1", "name": "桑多涅", "enabled": True},
            {"appid": "b2", "name": "沃雅妮莎", "enabled": True},
            {"appid": "b3", "name": "DeepSeek", "enabled": True},
            {"appid": "b4", "name": "哥伦比娅", "enabled": True},
            {"appid": "b5", "name": "奥黛塔", "enabled": True},
        ])
        clear()
        br._log_dedup.clear()
        for bid in ("b1", "b2", "b3", "b4", "b5"):
            br.log("群「安卓搞机」 陆嘉静：今天有空吗", appid=bid, cat="消息")
        got_m = [x for x in logs() if "今天有空吗" in x]
        disk = open(log_file, encoding="utf-8").read().splitlines()
        disk_m = [x for x in disk if "今天有空吗" in x]
        check("9e 5 只 bot 同消息合并成 1 行且标「5 只 bot 都收到」",
              len(got_m) == 1 and "（5 只 bot 都收到）" in got_m[0] and len(got_m[0]) <= 100
              and len(disk_m) == 1 and "（5 只 bot 都收到）" in disk_m[0],
              (got_m, disk_m))

        # 9f detail 档不合并，保留 5 只 bot 各自日志
        write_level(base, "detail")
        clear()
        for bid in ("b1", "b2", "b3", "b4", "b5"):
            br.log("群「安卓搞机」 陆嘉静：详细模式测试", appid=bid, cat="消息")
        got_d = [x for x in logs() if "详细模式测试" in x]
        check("9f detail 档不做多 bot 合并（保留全部 5 行）", len(got_d) == 5, len(got_d))
    finally:
        br._log_path = old_log_path


# ── 10 · 名字前加身份标识（群主 / 管理员 / 缓存复用 / 零额外请求） ──
def test_role_prefix():
    print("[10] 身份标识（群主 / 管理员 / 普通成员 / 缓存）")
    base, botdir = setup("simple")
    write_bots(base, [{"appid": APPID, "name": "惜月", "enabled": True}])
    gid = "8EC01109ABCDEF0123456789ABCDEF01"
    oid_owner = "11112222333344445555666677778888"
    oid_admin = "22223333444455556666777788889999"
    oid_member = "3333444455556666777788889999AAAA"
    oid_plain = "444455556666777788889999AAAABBBB"
    with open(os.path.join(botdir, "group_names.json"), "w", encoding="utf-8") as f:
        json.dump({gid: {"name": "安卓搞机", "members": 99, "ts": 1}}, f, ensure_ascii=False)
    with br._member_roles_lock:
        br._member_roles.clear()
        br._bot_group_roles.clear()

    # 10a 群主
    a_owner = FakeAuthor(oid_owner)
    a_owner.username = "陆嘉静"
    a_owner.member_role = "owner"
    m_owner = FakeMsg("r1", "卖挂", a_owner, [])
    m_owner.group_openid = gid
    clear()
    asyncio.run(br._handle_group(APPID, botdir, m_owner, "群消息(新事件)"))
    got = logs()
    check("10a 群主名字前加「群主 」",
          got and "群「安卓搞机」 群主 陆嘉静：卖挂" in got[0], got[:2])

    # 10b 管理员
    a_admin = FakeAuthor(oid_admin)
    a_admin.username = "张三"
    a_admin.member_role = "admin"
    m_admin = FakeMsg("r2", "晚上好", a_admin, [])
    m_admin.group_openid = gid
    clear()
    asyncio.run(br._handle_group(APPID, botdir, m_admin, "群消息(新事件)"))
    got_a = logs()
    check("10b 管理员名字前加「管理员 」",
          got_a and "群「安卓搞机」 管理员 张三：晚上好" in got_a[0], got_a[:2])

    # 10c 普通成员 / 拿不到身份都不加前缀
    a_mem = FakeAuthor(oid_member)
    a_mem.username = "李四"
    a_mem.member_role = "member"
    m_mem = FakeMsg("r3", "路过", a_mem, [])
    m_mem.group_openid = gid
    check("10c 普通成员不加前缀",
          br._person_label(botdir, oid_member, message=m_mem, gid=gid) == "李四",
          br._person_label(botdir, oid_member, message=m_mem, gid=gid))
    check("10d 拿不到身份不加前缀",
          br._person_label(botdir, oid_plain, nick="王五", gid=gid) == "王五",
          br._person_label(botdir, oid_plain, nick="王五", gid=gid))

    # 10e 缓存命中：不传 message 也能复用已有身份（零网络）
    check("10e 缓存复用：不传 message 仍识别「群主 陆嘉静」",
          br._person_label(botdir, oid_owner, nick="陆嘉静", gid=gid) == "群主 陆嘉静",
          br._person_label(botdir, oid_owner, nick="陆嘉静", gid=gid))

    # 10f 不串味：群主发命令针对普通成员时，目标成员绝不继承发送者的群主身份
    check("10f 目标成员不继承发送者的群主身份",
          br._person_label(botdir, oid_plain, message=m_owner, nick="王五", gid=gid) == "王五",
          br._person_label(botdir, oid_plain, message=m_owner, nick="王五", gid=gid))

    # 10g bot_state 缓存：记录 bot 群内 admin 后，按 appid / bot_ids 查得到
    bot_oid = "BBBBCCCCDDDDEEEEFFFF000011112222"
    with open(os.path.join(botdir, "bot_ids.json"), "w", encoding="utf-8") as f:
        json.dump({bot_oid: APPID}, f)
    br._note_bot_group_role(gid, APPID, "admin", botdir)
    check("10g bot_state 缓存命中 → 「管理员 惜月」",
          br._person_label(botdir, bot_oid, gid=gid) == "管理员 惜月",
          br._person_label(botdir, bot_oid, gid=gid))


# ── 11 · 双轨日志：两文件同时写 / 各自轮转 / 失败隔离 / log_text 切档 ──
def test_dual_track_logs():
    print("[11] 双轨日志（同时写 / 轮转 / 失败隔离 / log_text 切档）")
    base, botdir = setup("simple")
    # 双轨只在详细视角落盘 detail.log（简洁视角不写技术轨，省闪存）
    write_level(base, "detail")
    write_bots(base, [
        {"appid": "b1", "name": "桑多涅", "enabled": True},
        {"appid": "b2", "name": "奥黛塔", "enabled": True},
    ])
    old_lp, old_dp, old_max = br._log_path, br._log_detail_path, br._LOG_FILE_MAX_BYTES
    simple_file = os.path.join(base, "local_bot.log")
    detail_file = os.path.join(base, "local_bot.detail.log")
    br._log_path = simple_file
    br._log_detail_path = ""
    br._log_dedup.clear()
    try:
        # 11a simple 视角下：两文件同时写，detail= 进 detail 文件，正文进 simple 文件
        br.log("不接：话题已结束", appid="b1", cat="判定",
               detail="总模型：skip(reason=ended｜msg_id=ROBOT1.0_x1｜bot_state=admin)")
        # 11b 无 detail= 的行，两文件都写同一句
        br.log("已上线：桑多涅", appid="b1", cat="系统")
        # 11c lv="detail" 只进 detail 文件，不进 simple 文件
        br.log("技术细节：code=40062003 http=403 mentions=[u1]", appid="b1", cat="系统", lv="detail")
        # 11d 多 bot 同消息：simple 文件合并为 1 行，detail 文件保留 2 行
        br.log("群「安卓搞机」 群主 陆嘉静：测试双轨", appid="b1", cat="消息")
        br.log("群「安卓搞机」 群主 陆嘉静：测试双轨", appid="b2", cat="消息")

        s_lines = open(simple_file, encoding="utf-8").read().splitlines()
        d_lines = open(detail_file, encoding="utf-8").read().splitlines()
        check("11a simple 写白话、detail 写 detail=（含 skip/msg_id/bot_state）",
              any("不接：话题已结束" in x and "ROBOT1.0_" not in x for x in s_lines)
              and any("总模型：skip(reason=ended｜msg_id=ROBOT1.0_x1｜bot_state=admin)" in x for x in d_lines),
              (s_lines, d_lines))
        check("11b 无 detail= 的行两个文件都有（详细档不缺行）",
              any("已上线：桑多涅" in x for x in s_lines)
              and any("已上线：桑多涅" in x for x in d_lines), (s_lines, d_lines))
        check("11c lv=detail 只写进 detail 文件，不污染 simple 文件",
              not any("code=40062003" in x for x in s_lines)
              and any("code=40062003 http=403 mentions=[u1]" in x for x in d_lines),
              (s_lines, d_lines))
        check("11d 多 bot 同消息：simple 合并 1 行，detail 留 2 行",
              len([x for x in s_lines if "测试双轨" in x]) == 1
              and len([x for x in d_lines if "测试双轨" in x]) == 2,
              (s_lines, d_lines))

        # 11e log_text 按档位读不同文件（无需重启）
        t_simple = br.log_text(50, "simple")
        t_detail = br.log_text(50, "detail")
        check("11e log_text('simple') 与 log_text('detail') 读到对应档位不同内容",
              "不接：话题已结束" in t_simple and "code=40062003" not in t_simple
              and "总模型：skip(" in t_detail and "code=40062003" in t_detail,
              (t_simple, t_detail))

        # 11f 写入失败互不影响
        bad_dir = os.path.join(base, "unwritable_dir")
        os.makedirs(bad_dir, exist_ok=True)
        br._log_detail_path = bad_dir  # detail 写目录必败
        br.log("隔离测试A", appid="b1", cat="系统")
        s_after = open(simple_file, encoding="utf-8").read()
        br._log_detail_path = detail_file
        br._log_path = bad_dir         # simple 写目录必败
        br.log("隔离测试B", appid="b1", cat="系统", detail="隔离测试B详细")
        d_after = open(detail_file, encoding="utf-8").read()
        check("11f 一侧写入失败不影响另一侧落盘",
              "隔离测试A" in s_after and "隔离测试B详细" in d_after,
              (s_after[-120:], d_after[-120:]))

        # 11g 两个文件各自独立轮转（2 份上限）
        rot_dir = tempfile.mkdtemp(prefix="dualrot_")
        br._log_path = os.path.join(rot_dir, "local_bot.log")
        br._log_detail_path = ""
        br._LOG_FILE_MAX_BYTES = 256
        for i in range(30):
            br.log("轮转测试行 %02d XXXXXXXXXXXXXXXX" % i, appid="b1", cat="系统",
                   detail="轮转详细测试行 %02d YYYYYYYYYYYYYYYYYYYYYYYY" % i)
        rfiles = sorted(os.listdir(rot_dir))
        check("11g 两份文件各自轮转，共 4 份（.log / .log.1 / .detail.log / .detail.log.1）",
              rfiles == ["local_bot.detail.log", "local_bot.detail.log.1",
                         "local_bot.log", "local_bot.log.1"], rfiles)
    finally:
        br._log_path = old_lp
        br._log_detail_path = old_dp
        br._LOG_FILE_MAX_BYTES = old_max


def main():
    test_cats()
    test_levels()
    test_error()
    test_summary()
    test_one_message()
    test_no_bot_tag()
    test_display_name()
    test_readable_names()
    test_simple_overhaul()
    test_role_prefix()
    test_dual_track_logs()
    bad = [n for n, ok in RESULT if not ok]
    print("\n==== 日志格式：%d/%d 通过 ====" % (len(RESULT) - len(bad), len(RESULT)))
    if bad:
        print("失败的检查：" + "、".join(bad))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
