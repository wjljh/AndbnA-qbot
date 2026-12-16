#!/usr/bin/env bash
# 上传前自检：确认仓库里没有签名库与口令
# 本脚本绝不内嵌任何真实口令：需要比对的口令从环境变量或 ~/.gradle/gradle.properties 读。
# （历史教训：2026-12 曾把口令拆成 P1..P4 拼接写在这里，等于公开在仓库里。）
set -u
fail=0

PROPS="$HOME/.gradle/gradle.properties"
STORE_PW="${ANDBNA_STORE_PASSWORD:-}"
KEY_PW="${ANDBNA_KEY_PASSWORD:-}"
if [ -z "$STORE_PW" ] && [ -f "$PROPS" ]; then
  STORE_PW=$(awk -F= '/^andbnaStorePassword=/{print substr($0, index($0,"=")+1); exit}' "$PROPS")
fi
if [ -z "$KEY_PW" ] && [ -f "$PROPS" ]; then
  KEY_PW=$(awk -F= '/^andbnaKeyPassword=/{print substr($0, index($0,"=")+1); exit}' "$PROPS")
fi

# 只在内存里拼，不落盘、不打印
NEEDLES=""
[ -n "$STORE_PW" ] && NEEDLES="$STORE_PW"
[ -n "$KEY_PW" ] && NEEDLES="${NEEDLES:+$NEEDLES|}$KEY_PW"

echo '== 1) 签名库/密钥文件 =='
if git ls-files | grep -E '\.(jks|keystore)$|keystore\.properties$'; then
  echo '  x 发现签名库/密钥文件，请从索引移除'; fail=1
else echo '  ok 无'; fi

echo '== 2) 本地路径文件 =='
if git ls-files | grep -E 'local\.properties$'; then echo '  x local.properties 在索引里'; fail=1; else echo '  ok 无'; fi

echo '== 3) 内容里的口令/密钥 =='
PATTERN='sk-[A-Za-z0-9]{20,}|enc:v1:[A-Za-z0-9+/=]{20,}'
if [ -n "$NEEDLES" ]; then PATTERN="$NEEDLES|$PATTERN"; fi
if git grep -nE "$PATTERN" -- . >/dev/null 2>&1; then
  echo '  x 命中可疑字符串（不打印内容以免二次泄露）：'
  git grep -lE "$PATTERN" -- . | head -5; fail=1
else echo '  ok 无'; fi

echo '== 4) 构建产物 =='
if git ls-files | grep -E '(^|/)build/|.*\.apk$'; then echo '  x 构建产物或 APK 在索引里'; fail=1; else echo '  ok 无'; fi

echo '== 5) 仓库体积 =='
du -sh .git | cut -f1
echo
[ $fail -eq 0 ] && echo '结论：可以上传' || echo '结论：先修掉上面的问题'
exit $fail
