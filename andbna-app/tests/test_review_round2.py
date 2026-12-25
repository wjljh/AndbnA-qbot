"""第二轮复审的权限、动作和并发回归。"""
import asyncio
import shutil
import threading
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

import test_group_send as fixture
from test_group_send import BOT_APPID as APP, OWNER_OID as OWNER, GID_TEST as GID, br


KEY = "g" + GID
SEND = '<group_send group="测试群">通知</group_send>'
ANN = [{"content": "当前须知"}]


class Review(unittest.IsolatedAsyncioTestCase):
    @classmethod
    def tearDownClass(cls):
        br._arc_flush(force=True)
        shutil.rmtree(fixture.TMP, ignore_errors=True)

    def setUp(self):
        fixture.reset_state()
        br._gm_announce_cache_clear()
        self.d = fixture.setup_base(self._testMethodName)
        br._bots[APP]["botdir"] = self.d
        self.mid = 0

    def write(self, name, data):
        fixture.write_json(str(Path(self.d, name)), data)

    async def ask(self, output, question="请转告"):
        self.mid += 1
        m = fixture.make_c2c_msg(question, mid="r2_%d" % self.mid)
        with patch.object(br, "_call_llm_sync", return_value=output):
            await br._handle_c2c(APP, self.d, m)
        return m._api

    def test_owner_sources(self):
        path = Path(self.d, "owner.json")
        self.write("owner.json", {"member_openid": "old"})
        br._note_chat(self.d, "c2c", "new")
        self.assertEqual(br._owner_openid(self.d), "old")
        self.assertEqual(br._load_json(path, {}), {"member_openid": "old"})
        path.unlink()
        self.write("known_chats.json", {"chats": [{"kind": "c2c", "openid": "first"}]})
        br._note_chat(self.d, "c2c", "next")
        self.assertEqual(br._owner_openid(self.d), "first")
        self.assertFalse(path.exists())
        path.write_text("{")
        br._note_chat(self.d, "c2c", "next")
        self.assertFalse(br._is_owner_msg(self.d, None, "pfirst"))
        self.assertEqual(path.read_text(), "{")
        path.unlink()
        Path(self.d, "known_chats.json").write_text("{")
        br._note_chat(self.d, "c2c", "next")
        self.assertFalse(path.exists())
        self.assertFalse(br._owner_openid(self.d))
        Path(self.d, "known_chats.json").unlink()
        br._note_chat(self.d, "c2c", "initial")
        self.assertEqual(br._owner_openid(self.d), "initial")
        with patch("builtins.open", side_effect=PermissionError):
            self.assertFalse(br._gn_is_owner(self.d, None, "pinitial"))
            br._note_chat(self.d, "c2c", "new")
        self.assertEqual(br._owner_openid(self.d), "initial")

    def test_archive_scope(self):
        for kind, cid, body in [("group", "a", "needle 本群"), ("group", "b", "needle 他群"),
                                ("c2c", "a", "#群记 needle 私聊")]:
            br._arc_put(self.d, kind, cid, "u", body)
            br._arc_reply(self.d, kind, cid, "replyneedle " + body)
        br._arc_flush(force=True)
        info = br._arc_connect(self.d)
        with self.assertRaises(TypeError):
            br.archive_search(self.d, "needle")
        for mode in [info["mode"], "LIKE"]:
            with patch.dict(info, mode=mode):
                for q in ["needle", "replyneedle"]:
                    route, rows = br.archive_search(self.d, q, "group", "a", 1)
                    self.assertEqual(route, mode)
                    self.assertEqual([r[3] for r in rows], ["needle 本群"])
                self.assertEqual(br.archive_search(self.d, "私聊", "group", "a")[1], [])

    async def test_discarded_actions(self):
        for raw in ["思考：" + SEND + "。end收到", "<think>" + SEND + "</think>收到",
                    "【分析：" + SEND + "】收到"]:
            api = await self.ask(raw)
            self.assertFalse(api.group_attempts)
            self.assertEqual(api.c2c_sent[0]["content"], "收到")
        self.assertEqual(br._gn_load(self.d, GID), [])

    async def test_invalid_batch(self):
        for bad in ['<group_send group="甲">' + SEND + '</group_send>',
                    '<group_send group="甲"><group_note group="乙">x</group_send></group_note>',
                    '<group_send group="甲">剩余', '<group_send>缺群名</group_send>',
                    '<group_send group="">空群名</group_send>', '</group_send>',
                    '<group_send group="甲" group="乙">冲突</group_send>']:
            api = await self.ask(SEND + bad)
            self.assertFalse(api.group_attempts)
            self.assertIn("未执行", api.c2c_sent[0]["content"])
            self.assertFalse(br._gn_load(self.d, GID))

    async def test_ambiguous_target(self):
        self.write("group_names.json", {GID: "开发测试群", fixture.GID_DEV: GID[:8]})
        self.write("known_chats.json", {"chats": [
            {"kind": "group", "openid": fixture.GID_DEV, "name": "开发测试群"}]})
        self.assertEqual(br._gn_resolve_group(self.d, "开发测试群", fuzzy=False)[0], "ambiguous")
        br._gn_add(self.d, GID, "保留")
        br._gn_add(self.d, fixture.GID_DEV, "也保留")
        api = await self.ask(SEND.replace("测试群", GID[:8]))
        self.assertFalse(api.group_attempts)
        self.assertIn("匹配到", api.c2c_sent[0]["content"])
        for target in [GID[:8], "开发"]:
            api = await self.ask("", "#群忘 %s 全部" % target)
            self.assertNotIn("已清空", api.c2c_sent[0]["content"])
        for gid in [GID, fixture.GID_DEV]:
            self.assertEqual(len(br._gn_load(self.d, gid)), 1)

    def history(self):
        br._remember_many(self.d, KEY, [("user", "%02d-" % i + "字" * 3100) for i in range(30)])

    async def compress(self, call):
        with patch.object(br, "_ctx_window", return_value=1000), \
             patch.object(br, "_conf_for", return_value={"model": "summary"}), \
             patch.object(br, "_call_llm_sync", side_effect=call):
            return await br._maybe_compress(self.d, KEY, APP)

    async def test_invalidation(self):
        for operation in ["delete", "undo", "clear"]:
            self.history()

            def change(*args):
                if operation == "clear":
                    br.memory_clear(self.d)
                else:
                    br.memory_delete(self.d, KEY)
                    if operation == "undo":
                        br.memory_undo(self.d)
                return "旧摘要"

            self.assertFalse(await self.compress(change))
            self.assertEqual(br._summary_of(self.d, KEY), {})
            br.memory_clear(self.d)
        self.history()

        async def fetch(*args, **kwargs):
            br.memory_delete(self.d, KEY)
            return ANN

        with patch.object(br, "_gm_announces", fetch), \
             patch.object(br, "group_admin_conf", return_value={"announces": True}):
            await br._gm_trigger_announces_after_compress(self.d, KEY, APP)
        self.assertFalse(br._gm_snapshot(self.d, GID))
        self.assertNotIn(KEY, br._memory(self.d))

    def test_notes_read_error(self):
        path = Path(br._gn_path(self.d, GID))
        self.assertTrue(br._gn_add(self.d, GID, "新建")["ok"])
        self.assertTrue(br._gn_delete(self.d, GID, "全部")["ok"])
        self.assertTrue(br._gn_add(self.d, GID, "合法空")["ok"])
        for raw in ['{', '{}', '{"items":[{"text":"好"},null]}']:
            path.write_text(raw)
            self.assertFalse(br._gn_add(self.d, GID, "禁止")["ok"])
            self.assertFalse(br._gn_delete(self.d, GID, "全部")["ok"])
            self.assertEqual(path.read_text(), raw)
        with patch.object(br, "_read_optional_json", side_effect=PermissionError), \
             patch.object(br, "_gn_save") as save, patch.object(br, "log") as log:
            self.assertFalse(br._gn_add(self.d, GID, "禁止")["ok"])
            save.assert_not_called()
            log.assert_called()

    async def test_receipt_persisted(self):
        for target, expected in [("重名群", "匹配到"), ("无此群", "没找到"), ("测试群", "失败")]:
            with patch.object(br, "_gn_save", return_value=False):
                api = await self.ask('<group_note group="%s">明天开会</group_note>已记下' % target,
                                     "记会议" + target)
            actual = api.c2c_sent[0]["content"]
            self.assertIn(expected, actual)
            self.assertNotIn("已记下", actual)
            self.assertEqual(br._memory(self.d)["p" + OWNER][-1][:2], ["assistant", actual])
            br._arc_flush(force=True)
            rows = br.archive_search(self.d, "记会议" + target, "c2c", OWNER)[1]
            self.assertEqual(rows[-1][4], actual)

    async def test_snapshot_lifecycle(self):
        br._remember(self.d, KEY, "user", "过期公告", br._GM_ANNOUNCE_UID)
        self.write("group_admin/%s.json" % GID, {"announces": True})

        self.write("summary/%s.json" % KEY, {"summary": "过期公告", "covered": 1})

        def context():
            return str(br._build_messages(self.d, KEY, "", "你好"))

        with patch.object(br, "_gm_announces", side_effect=[ANN, None, []]):
            self.assertTrue(await br._gm_sync_announces(self.d, GID))
            self.assertFalse(await br._gm_sync_announces(self.d, GID))
            self.assertIn("当前须知", context())
            self.assertNotIn("过期公告", context())
            self.write("group_admin/%s.json" % GID, {"announces": False})
            self.assertNotIn("当前须知", context())
            self.write("group_admin/%s.json" % GID, {"announces": True})
            self.assertTrue(await br._gm_sync_announces(self.d, GID))
            self.assertNotIn("当前须知", context())
            self.assertNotIn("过期公告", br._rows_text(br._memory(self.d)[KEY]))

    async def test_summary_boundary(self):
        self.history()
        inputs = []

        def summarize(conf, msgs, *args):
            inputs.append(msgs[0]["content"].split("【新增对话】\n")[1])
            return "新摘要"

        for index in range(0, 20, 3):
            self.assertTrue(await self.compress(summarize))
            end = min(index + 3, 20)
            self.assertEqual(br._summary_of(self.d, KEY)["covered"], end)
            self.assertEqual(inputs[-1], br._rows_text(br._memory(self.d)[KEY][index:end]))
            self.assertLessEqual(len(inputs[-1]), 12000)

    async def test_send_limit(self):
        api = await self.ask(SEND + SEND.replace("测试群", GID[:8]).replace("通知", "通知⟦AT3⟧")
                             + "".join(SEND.replace("通知", x) for x in "甲乙丙") + "都发了")
        self.assertEqual([m["content"] for m in api.group_attempts], ["通知", "甲", "乙"])
        receipt = api.c2c_sent[0]["content"]
        self.assertEqual(receipt.count("已替你发到"), 3)
        self.assertIn("重复", receipt)
        self.assertIn("最多代发 3 条", receipt)

    async def test_cancel_announcement(self):
        ready = asyncio.Event()
        api = SimpleNamespace(_http=object())

        async def slow(*args, **kwargs):
            ready.set()
            await asyncio.Event().wait()

        with patch.object(br, "_gm_call", slow), patch.object(asyncio, "wait_for", wraps=asyncio.wait_for) as wait:
            leader = asyncio.create_task(br._gm_announces(api, GID, APP))
            await ready.wait()
            follower = asyncio.create_task(br._gm_announces(api, GID, APP))
            await asyncio.sleep(0)
            self.assertEqual(wait.call_args.kwargs["timeout"], 15)
            leader.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await leader
            self.assertIsNone(await asyncio.wait_for(follower, 1))
            self.assertFalse(br._gm_announce_inflight)

    def test_at_identity(self):
        users = [{"id": "ABCD1234X", "username": "甲"}, {"id": "XYZ98765", "username": "ABCD1234"}]
        self.assertEqual(br._resolve_at_tags("<at>ABCD1234</at>", users)[1], [])
        users[1]["username"] = "用户ABCD1234"
        self.assertEqual(br._resolve_at_tags("<at>用户:ABCD1234</at>", users)[1], ["ABCD1234X"])
        self.assertEqual(br._resolve_at_tags("<at>用户ABCD1234</at>", users)[1], [])

        users[1]["username"] = "用户:ABCD1234"
        self.assertEqual(br._resolve_at_tags("<at>用户:ABCD1234</at>", users)[1], [])

    async def test_at_outputs(self):
        raw = '<@!bad><qqbot-at-user id="bad"/>⟦AT0⟧<at>甲</at>你好<at'
        plain, ids = br._resolve_at_tags(raw, [{"id": "real", "username": "甲"}])
        self.assertEqual(br._at_markdown(plain, ids), '<qqbot-at-user id="real"/>你好')
        for n in range(116, 121):
            self.assertEqual(br._clean_reply("字" * n + "<at>甲</at>"), "字" * n)
        self.assertEqual(br._clean_reply("字" * 115 + "<at>甲</at>"), "字" * 115 + "<at>甲</at>")
        self.assertEqual(br._at_markdown("⟦AT4⟧文字", []), "文字")
        m = fixture.make_group_msg("警告")
        with patch.object(br, "_reply", AsyncMock(return_value=raw)):
            await br._gm_warn(APP, self.d, m, GID, "甲", {}, 1, "警告", "real", "mid")
        md = m._api.group_sent[0]["markdown"]["content"]
        self.assertEqual(md.count("qqbot-at-user"), 1)
        self.assertIn('id="real"', md)
        self.assertNotRegex(md, "bad|⟦|<at|</at")

    async def test_muted(self):
        self.write("groups/%s.json" % GID, {"enabled": False})
        api = await self.ask(SEND + "已发送")
        self.assertFalse(api.group_attempts)
        self.assertIn("静音", api.c2c_sent[0]["content"])
        self.assertEqual(br._gn_load(self.d, GID), [])

    async def test_same_second_welcome(self):
        conf = {"welcome": {"enabled": True, "at": True}}
        api = fixture.FakeApi()
        with patch.object(br, "group_admin_conf", return_value=conf), patch.object(br, "_GM_CLAIM_JITTER", 0):
            for oid, eid in [("new1", "ev1"), ("new2", "ev2"), ("new3", ""), ("new4", "")]:
                ev = SimpleNamespace(_api=api, group_openid=GID, member_openid=oid, event_id=eid, timestamp=42)
                self.assertTrue(await br.group_admin_member_add(APP, self.d, ev))
        self.assertEqual(len(api.group_sent), 4)

    async def test_writes_off_loop(self):
        event_thread = threading.get_ident()
        seen = {}
        original = br._save_json

        def record(path, *args, **kw):
            seen.setdefault(str(path), []).append(threading.get_ident())
            return original(path, *args, **kw)

        with patch.object(br, "_save_json", record):
            await self.ask("", "#群记 测试群 测试")
            await self.ask("", "#群忘 测试群 全部")
            await self.ask(SEND)
            await self.ask('<group_note group="测试群">再记一次</group_note>')
            with patch.object(br, "_gm_announces", return_value=ANN), \
                 patch.object(br, "group_admin_conf", return_value={"announces": True}):
                await br._gm_sync_announces(self.d, GID)
            self.write("groups/%s.json" % GID, {"enabled": False})
            await br._handle_group(APP, self.d, fixture.make_group_msg("测试"), "群@")
        for path, count in [(br._gn_path(self.d, GID), 4), (br._gm_members_path(self.d, GID), 1),
                            (br._gm_snapshot_path(self.d, GID), 1)]:
            self.assertEqual(len(seen[path]), count)
            self.assertNotIn(event_thread, seen[path])


if __name__ == "__main__":
    unittest.main(verbosity=2)
