#!/usr/bin/env bash
# 推 v* tag 之前，驗「這個 tag 自己身上」有沒有帶齊發布資料。
#
# CI 與 F-Droid 都是 checkout tag 指向的 commit，再讀
# fastlane/metadata/android/<locale>/changelogs/<versionCode>.txt。
# 只要 changelog 比 tag 晚一步提交，release notes 就會退化成 commit 清單、
# F-Droid 的「新功能」也空白 —— 而兩邊都不報錯。2026-12-09 的 v1.8.5 就是這樣漏的。
#
# 用法：scripts/check-release.sh v1.8.6
set -u

TAG="${1:-}"
[ -n "$TAG" ] || { echo "用法: $0 <tag>   例如: $0 v1.8.6" >&2; exit 2; }
git rev-parse -q --verify "refs/tags/$TAG" >/dev/null || { echo "✗ 本機沒有 tag $TAG" >&2; exit 2; }

# 一律讀 tag 的樹，不讀工作區：兩者可能不同，而 CI 只看得到前者。
show() { git show "refs/tags/$TAG:$1" 2>/dev/null; }
VN=$(show app/build.gradle | grep -oP 'versionName\s+"\K[^"]+' | head -1)
VC=$(show app/build.gradle | grep -oP 'versionCode\s+\K[0-9]+' | head -1)

fail=0
[ "v$VN" = "$TAG" ] || { echo "✗ tag $TAG 與 versionName '$VN' 不一致" >&2; fail=1; }

for loc in en-US zh-TW; do
    if show "fastlane/metadata/android/$loc/changelogs/$VC.txt" >/dev/null; then
        echo "✓ $loc/changelogs/$VC.txt"
    else
        echo "✗ 缺少 $loc/changelogs/$VC.txt —— 先補檔案並提交，再重打 tag" >&2
        fail=1
    fi
done

# NR_PROXY_BUILD_TAG 是判斷執行中的行程載入哪一版 .so 的唯一依據，不可漂移。
show app/src/main/cpp/simple-socks5.c | grep -q "\"$VN " \
    || { echo "✗ NR_PROXY_BUILD_TAG 不是以 \"$VN \" 開頭" >&2; fail=1; }

[ "$fail" = 0 ] && echo "✓ 可以發布"
exit $fail
