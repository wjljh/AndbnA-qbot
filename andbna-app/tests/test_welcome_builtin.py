# -*- coding: utf-8 -*-
"""内置欢迎语：唯一来源 + 覆盖校验（2.2.0 · 常量去重后补的护栏）。

欢迎语以前在两边各写一份（Kotlin ui/BotEditScreen.kt 的 BUILTIN_WELCOMES 与
bot_runner._GM_WELCOME_BUILTIN），改一处漏一处就出现「新建的 bot 落盘成旧文案」。
现在只有 Python 一份，Kotlin 通过 BotHost.builtinWelcomes() 读 —— 这个测试守两件事：

  A) builtin_welcomes() 的结构（generic + items）与内容（非空、无自带「自定义：」前缀）
  B) assets/personas 里每只内置人格在表里都有欢迎语（新增人格忘了配，这里立刻红）

    cd andbna-app && python3 tests/test_welcome_builtin.py
"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "app", "src", "main", "python"))

import bot_runner as br  # noqa: E402

ASSETS = os.path.join(HERE, "..", "app", "src", "main", "assets", "personas")


def check(ok, msg):
    print(("PASS " if ok else "FAIL ") + msg)
    return 1 if ok else 0


def main():
    ok = total = 0
    raw = br.builtin_welcomes()
    data = json.loads(raw)

    total += 1; ok += check(isinstance(data, dict) and set(data) == {"generic", "items"},
                            "结构是 {generic, items}")
    total += 1; ok += check(bool(str(data.get("generic") or "").strip()), "通用兜底非空")
    items = data.get("items") or {}
    total += 1; ok += check(len(items) >= 1, "至少一条内置欢迎语（%d 条）" % len(items))
    total += 1; ok += check(all(str(v).strip() for v in items.values()), "没有空文案")
    total += 1; ok += check(not any(k.startswith("自定义") for k in items), "键不带「自定义：」前缀")

    names = []
    if os.path.isdir(ASSETS):
        for fn in sorted(os.listdir(ASSETS)):
            if fn.endswith(".txt"):
                names.append(br._strip_tier(fn[: -len(".txt")]))
    total += 1; ok += check(bool(names), "读到 assets/personas（%d 只）" % len(names))
    missing = [n for n in names if n not in items]
    total += 1; ok += check(not missing, "每只内置人格都有欢迎语" + ("，缺：" + "、".join(missing) if missing else ""))

    print("\n==== 内置欢迎语：%d/%d 通过 ====" % (ok, total))
    return 0 if ok == total else 1


if __name__ == "__main__":
    sys.exit(main())
