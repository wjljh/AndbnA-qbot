"""回归测试：GROUP_AT_MESSAGE_CREATE 回群 msg_id 取错成 event_id（ServerError('请求参数msg_id无效或越权')）。

覆盖：
1. _unique_msg_id 对 botpy 原生 GroupMessage / C2CMessage（同时带 event_id 和 id）必须取 d.id，不能取 event_id；
2. _unique_msg_id 在 message.id 缺失但 raw 为完整网关信封时，必须取 raw.d.id / raw.d.message.id，不能取外层 raw.id；
3. _unique_msg_id 直接收到网关 dict 时同样取 d.id 而非外层信封 id；
4. 仅含 event_id 的旧桩对象仍能兜底取到 event_id（去重兼容）；
5. 端到端 _handle_group(..., "群@") 收到 botpy 原生形态 GroupMessage（带 event_id 与 id）时，
   post_group_message 收到的 msg_id 是 ROBOT1.0_... 而非 GROUP_AT_MESSAGE_CREATE:...；
6. parse_group_at_message_create 解析真实 GROUP_AT_MESSAGE_CREATE 载荷时保留 raw / 昵称 / member_role / msg_idx 且 id 为 d.id；
7. 同一 bot 同时在「全量消息群（GROUP_MESSAGE_CREATE）」与「仅 @ 群（GROUP_AT_MESSAGE_CREATE）」回复，
   两个群都带上各自正确的 (group_openid, msg_id) 且不串台。
"""
import asyncio
import json
import os
import sys
import tempfile
import types

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "python"))
import bot_runner as br

FAILS = []


def check(name, cond, detail=""):
    if cond:
        print("  PASS:", name)
    else:
        print("  FAIL:", name, "|", detail)
        FAILS.append((name, detail))


class FakeAuthor:
    def __init__(self, member_openid):
        self.member_openid = member_openid


class BotpyStyleGroupMessage:
    """与 botpy 1.2.1 的 GroupMessage 严格同形：只有 __slots__，同时带 id 与 event_id，无 raw。"""
    __slots__ = ("_api", "content", "id", "message_reference", "mentions",
                 "attachments", "msg_seq", "timestamp", "event_id", "author", "group_openid")

    def __init__(self, api, event_id, data):
        self._api = api
        self.event_id = event_id
        self.id = data.get("id")
        self.content = data.get("content")
        self.group_openid = data.get("group_openid")
        self.author = FakeAuthor((data.get("author") or {}).get("member_openid"))
        self.mentions = []
        self.attachments = []
        self.message_reference = None
        self.msg_seq = None
        self.timestamp = data.get("timestamp")


class FakeApi:
    def __init__(self):
        self.calls = []

    async def post_group_message(self, **kw):
        # 模拟 QQ 服务端校验：把 event_id 当 msg_id 必拒
        mid = str(kw.get("msg_id") or "")
        if mid.startswith("GROUP_AT_MESSAGE_CREATE:") or mid.startswith("GROUP_MESSAGE_CREATE:"):
            raise RuntimeError("ServerError('请求参数msg_id无效或越权')")
        self.calls.append(dict(kw))
        return {"id": "SENT_" + str(len(self.calls))}


def test_unique_msg_id_priority():
    print("[1] _unique_msg_id 字段与层级优先级")
    real_mid = "ROBOT1.0_realMessageIdForGroupAt1234567890"
    ev_id = "GROUP_AT_MESSAGE_CREATE:evt_85chars_fake_id_abcdef"

    # 1a. botpy 原生 GroupMessage：同时带 id 和 event_id
    gmsg = BotpyStyleGroupMessage(
        api=None,
        event_id=ev_id,
        data={"id": real_mid, "content": "还活着不", "group_openid": "BEF5FBD59DBD0ADCFFE8BEDBDEA280E7",
              "author": {"member_openid": "32933F5951E59C1D675341B4665E680A"}},
    )
    field, mid = br._unique_msg_id(gmsg)
    check("1a botpy GroupMessage 优先取 id 而非 event_id",
          field == "id" and mid == real_mid, (field, mid))

    # 1b. botpy 原生 C2CMessage 同形对象
    c2c = types.SimpleNamespace(id="ROBOT1.0_c2c_real", event_id="C2C_MESSAGE_CREATE:evt_1")
    field, mid = br._unique_msg_id(c2c)
    check("1b botpy C2CMessage 优先取 id 而非 event_id",
          field == "id" and mid == "ROBOT1.0_c2c_real", (field, mid))

    # 1c. message.id 为空但 raw 是网关信封（外层 raw.id 是 event_id，内层 d.id 才是 msg_id）
    wrapped = types.SimpleNamespace(
        id="",
        event_id=ev_id,
        raw={"op": 0, "t": "GROUP_AT_MESSAGE_CREATE", "id": ev_id, "d": {"id": real_mid}},
    )
    field, mid = br._unique_msg_id(wrapped)
    check("1c raw.d.id 优先于外层 raw.id 与 message.event_id",
          field == "id" and mid == real_mid, (field, mid))

    # 1d. 嵌套 d.message.id 优先于 d.id 与外层 raw.id
    nested = types.SimpleNamespace(
        raw={"id": ev_id, "d": {"id": "D_ID", "message": {"id": "INNER_MSG_ID"}}},
    )
    field, mid = br._unique_msg_id(nested)
    check("1d raw.d.message.id 优先于 raw.d.id 与 raw.id",
          field == "id" and mid == "INNER_MSG_ID", (field, mid))

    # 1e. 直接传网关信封 dict
    raw_dict = {"op": 0, "t": "GROUP_AT_MESSAGE_CREATE", "id": ev_id, "d": {"id": real_mid}}
    field, mid = br._unique_msg_id(raw_dict)
    check("1e 裸网关 dict 取 d.id 而非外层信封 id",
          field == "id" and mid == real_mid, (field, mid))

    # 1f. 显式 msg_id 字段仍然最高优先级
    explicit = types.SimpleNamespace(msg_id="EXPLICIT_MID", id="OTHER_ID", event_id=ev_id)
    field, mid = br._unique_msg_id(explicit)
    check("1f 显式 msg_id 优先于 id 与 event_id",
          field == "msg_id" and mid == "EXPLICIT_MID", (field, mid))

    # 1g. 只有 event_id 时兜底返回 event_id（保持去重兼容）
    ev_only = types.SimpleNamespace(event_id="EV_ONLY_123")
    field, mid = br._unique_msg_id(ev_only)
    check("1g 仅有 event_id 时仍可兜底返回",
          field == "event_id" and mid == "EV_ONLY_123", (field, mid))


def test_parse_group_at_message_create_preserves_fields():
    print("[2] parse_group_at_message_create 用 _GroupMsg 保留完整字段")
    real_mid = "ROBOT1.0_atPayloadRealId987654321"
    ev_id = "GROUP_AT_MESSAGE_CREATE:evt_99999"
    payload = {
        "op": 0,
        "s": 154,
        "t": "GROUP_AT_MESSAGE_CREATE",
        "id": ev_id,
        "d": {
            "author": {
                "bot": False,
                "id": "08AA0000000000000000000000000001",
                "member_nickname": "郁悒",
                "member_openid": "08AA0000000000000000000000000001",
                "member_role": "admin",
                "username": "郁悒",
            },
            "content": "陪我玩一天",
            "group_id": "BEF5FBD59DBD0ADCFFE8BEDBDEA280E7",
            "group_openid": "BEF5FBD59DBD0ADCFFE8BEDBDEA280E7",
            "id": real_mid,
            "message_scene": {
                "ext": [
                    "msg_idx=REFIDX_bpONZt_test_idx_123",
                    "auth_token=dummy_token",
                ],
                "source": "default",
            },
            "message_type": 0,
            "timestamp": "2026-12-30T18:30:56+08:00",
        },
    }

    # 造一个最小 botpy.connection.ConnectionState 替身验证补丁安装与分发
    fake_botpy = types.ModuleType("botpy")
    fake_conn = types.ModuleType("botpy.connection")

    class FakeConnectionState:
        def __init__(self, api):
            self.api = api
            self.dispatched = []

        def _dispatch(self, ev, msg):
            self.dispatched.append((ev, msg))

        def parse_group_at_message_create(self, p):
            self._dispatch("group_at_message_create", BotpyStyleGroupMessage(self.api, p.get("id"), p.get("d", {})))

    fake_conn.ConnectionState = FakeConnectionState
    fake_botpy.connection = fake_conn
    old_botpy = sys.modules.get("botpy")
    old_conn = sys.modules.get("botpy.connection")
    sys.modules["botpy"] = fake_botpy
    sys.modules["botpy.connection"] = fake_conn
    try:
        ok = br._install_group_message_parser()
        check("2a 安装群消息解析器返回 True", ok is True, ok)
        api = FakeApi()
        st = FakeConnectionState(api)
        st.parse_group_at_message_create(payload)
        check("2b 分发了一条 group_at_message_create 事件",
              len(st.dispatched) == 1 and st.dispatched[0][0] == "group_at_message_create",
              st.dispatched)
        msg = st.dispatched[0][1]
        check("2c 解析后 id 为 d.id（ROBOT1.0_...）且 _unique_msg_id 命中 id",
              msg.id == real_mid and br._unique_msg_id(msg) == ("id", real_mid),
              (msg.id, br._unique_msg_id(msg)))
        check("2d 保留 author.username / member_role / author.bot / msg_idx / raw",
              (getattr(msg.author, "username", "") == "郁悒"
               and br._gm_member_role(msg) == "admin"
               and getattr(msg.author, "bot", None) is False
               and br._msg_idx_own(msg) == "REFIDX_bpONZt_test_idx_123"
               and isinstance(getattr(msg, "raw", None), dict)),
              (getattr(msg.author, "username", ""), br._gm_member_role(msg),
               getattr(msg.author, "bot", None), br._msg_idx_own(msg)))
    finally:
        if old_botpy is None:
            sys.modules.pop("botpy", None)
        else:
            sys.modules["botpy"] = old_botpy
        if old_conn is None:
            sys.modules.pop("botpy.connection", None)
        else:
            sys.modules["botpy.connection"] = old_conn


def test_e2e_multi_group_at_and_full_message():
    print("[3] 端到端：多群分别走 GROUP_MESSAGE_CREATE 与 GROUP_AT_MESSAGE_CREATE 都能回群")
    tmp = tempfile.mkdtemp(prefix="andbna_at_mid_")
    bot_id = "1905688928"
    botdir = os.path.join(tmp, bot_id)
    os.makedirs(botdir, exist_ok=True)
    gid_full = "20F289EFA34F46B605BCBE6BE45D4940"   # sudo rm -rf /bug（收 GROUP_MESSAGE_CREATE）
    gid_at = "BEF5FBD59DBD0ADCFFE8BEDBDEA280E7"     # AndbnA（只收 GROUP_AT_MESSAGE_CREATE）
    with open(os.path.join(botdir, "group_names.json"), "w", encoding="utf-8") as f:
        json.dump({
            gid_full: {"name": "sudo rm -rf /bug", "members": 287, "ts": 1},
            gid_at: {"name": "AndbnA", "members": 9, "ts": 1},
        }, f, ensure_ascii=False)
    with open(os.path.join(tmp, "llm.json"), "w", encoding="utf-8") as f:
        json.dump({
            "gate_enabled": False,
            "auto_reply": True,
            "reply_delay_min": 0,
            "reply_delay_max": 0,
            "log_level": "detail",
        }, f, ensure_ascii=False)

    old_base = br._base_dir
    old_reply = br._reply
    old_delay = br._reply_delay
    br._base_dir = tmp
    br._autochat_override.clear()
    br.set_group_autochat("", "", True)
    br._dedup.clear()
    br._seen_ids.clear()
    br._seen_set.clear()
    br._send_seq.clear()
    br._group_cache.clear()
    br._log_level_cache.clear()

    async def fake_reply(appid, bdir, key, who, text, images=None, extra_sys=""):
        return "活着呢：" + str(text or "")

    async def fake_delay(appid, skey, gconf, entry):
        return True

    br._reply = fake_reply
    br._reply_delay = fake_delay
    try:
        api = FakeApi()
        # 场景 A：AndbnA 收到 botpy 原生 GroupMessage（GROUP_AT_MESSAGE_CREATE，同时带 event_id 和 id）
        mid_at = "ROBOT1.0_andbna_at_real_id_137chars"
        ev_at = "GROUP_AT_MESSAGE_CREATE:evt_andbna_85chars"
        msg_at = BotpyStyleGroupMessage(
            api=api,
            event_id=ev_at,
            data={
                "id": mid_at,
                "content": "还活着不",
                "group_openid": gid_at,
                "author": {"member_openid": "32933F5951E59C1D675341B4665E680A"},
                "timestamp": "2026-12-30T18:51:15+08:00",
            },
        )
        asyncio.run(br._handle_group(bot_id, botdir, msg_at, "群@"))

        # 场景 B：sudo rm -rf /bug 收到 _GroupMsg（GROUP_MESSAGE_CREATE，群内被 @）
        mid_full = "ROBOT1.0_bug_group_real_id_117chars"
        msg_full = br._GroupMsg(api, {
            "op": 0,
            "t": "GROUP_MESSAGE_CREATE",
            "id": "GROUP_MESSAGE_CREATE:evt_bug_84chars",
            "d": {
                "id": mid_full,
                "content": "测试一下",
                "group_openid": gid_full,
                "mentions": [{"id": "SELF_1905688928", "is_you": True}],
                "author": {
                    "member_openid": "32933F5951E59C1D675341B4665E680A",
                    "username": "苏",
                    "member_role": "owner",
                    "bot": False,
                },
                "timestamp": "2026-12-30T18:52:00+08:00",
            },
        })
        asyncio.run(br._handle_group(bot_id, botdir, msg_full, "群消息(新事件)"))

        check("3a 两个群都成功发出回群请求", len(api.calls) == 2, api.calls)
        if len(api.calls) == 2:
            c_at, c_full = api.calls[0], api.calls[1]
            check("3b AndbnA（GROUP_AT_MESSAGE_CREATE）使用真实 d.id 且 group_openid 匹配",
                  c_at["group_openid"] == gid_at and c_at["msg_id"] == mid_at and c_at["msg_seq"] == 1,
                  c_at)
            check("3c sudo rm -rf /bug（GROUP_MESSAGE_CREATE）使用真实 d.id 且 group_openid 匹配",
                  c_full["group_openid"] == gid_full and c_full["msg_id"] == mid_full and c_full["msg_seq"] == 1,
                  c_full)
    finally:
        br._autochat_override.clear()
        br._base_dir = old_base
        br._reply = old_reply
        br._reply_delay = old_delay


if __name__ == "__main__":
    test_unique_msg_id_priority()
    test_parse_group_at_message_create_preserves_fields()
    test_e2e_multi_group_at_and_full_message()
    if FAILS:
        print("\nFAILED:", len(FAILS))
        for n, d in FAILS:
            print(" -", n, d)
        sys.exit(1)
    print("\nALL PASSED")
