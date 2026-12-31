#!/usr/bin/env bash
# 发版：编译 release 包 -> 校验签名 -> 算 sha256 -> 生成发行版说明 -> （可选）自动发布到 GitHub / Gitee
#
# 用法（项目根目录）：
#   bash release.sh -m "修复状态栏间距"          # 只产出 apk + 说明，手动上传
#   bash release.sh -m "..." --publish           # 自动建 Release 并上传附件（需 GITHUB_TOKEN / GH_TOKEN；Gitee 模式需 GITEE_TOKEN）
#
# 更新说明规范（弹窗里一个功能点一行、带数字序号）：
#   -m 条目用「；」分隔，如：-m "新增xx；修复yy；优化zz"
#   脚本会按条目生成 "1. 新增xx\n2. 修复yy\n3. 优化zz"，已有序号/纯换行写法也能自动整理。
#   就一句话时不加序号；分号后直接写下一条，不要把几个功能点写在同一条里。
#
# 发版前必须做的两件事：
#   1. 改 app/build.gradle.kts 里的 versionCode（+1）和 versionName
#      versionCode 不递增，老版本就收不到更新提示
#   2. 确认公开仓库已建好（源码与发行版同仓）
#
# 产物命名：build/qingyu_type_v<versionName>.apk（附件统一用这个名字）
# 分支约定：先开 release/v<versionName>，改版本号 -> 发版 -> 快进合入 master -> 在 master 上打 tag
#
# 环境变量：
#   GITHUB_REPO / REPO  默认 LHZ410/whisper-type
#   GITHUB_TOKEN        GitHub 自动发布令牌（或 GH_TOKEN；需 contents:write）
#   RELEASE_PLATFORM    github（默认）或 gitee（若仅设置了 GITEE_REPO 则自动切到 gitee）
#   GITEE_REPO          Gitee 仓库覆盖（如 owner/repo）
#   GITEE_TOKEN         Gitee 发布用令牌（只勾 projects 权限即可，别用账号密码）

set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

if [ -n "${RELEASE_PLATFORM:-}" ]; then
  PLATFORM="$RELEASE_PLATFORM"
elif [ -z "${GITHUB_REPO:-}" ] && [ -n "${GITEE_REPO:-}" ]; then
  PLATFORM="gitee"
else
  PLATFORM="github"
fi

case "$PLATFORM" in
  github)
    REPO="${GITHUB_REPO:-${REPO:-LHZ410/whisper-type}}"
    WEB_BASE="https://github.com"
    RAW_BASE="https://raw.githubusercontent.com"
    ;;
  gitee)
    REPO="${GITEE_REPO:-${REPO:-LHZ410/whisper-type}}"
    WEB_BASE="https://gitee.com"
    RAW_BASE="https://gitee.com"
    ;;
  *)
    echo "✗ 不支持的 RELEASE_PLATFORM: $PLATFORM（仅支持 github / gitee）"
    exit 2
    ;;
esac

APK=app/build/outputs/apk/release/app-release.apk
GRADLE=app/build.gradle.kts

NOTE=""
PUBLISH=0
for ((i = 1; i <= $#; i++)); do
  case "${!i}" in
    -m | --message)
      i=$((i + 1))
      [ "$i" -le $# ] || { echo "✗ -m/--message 缺少说明文本"; exit 2; }
      NOTE="${!i}"
      ;;
    --publish) PUBLISH=1 ;;
    -h | --help)
      sed -n '2,26p' "$0"; exit 0 ;;
    *) echo "未知参数: ${!i}"; exit 2 ;;
  esac
done

PY="$(command -v python3 || command -v python || true)"
[ -n "$PY" ] || { echo "✗ 找不到 python3"; exit 1; }

# ---------- 0. 版本号 ----------
CODE=$(grep -m1 'versionCode = ' "$GRADLE" | grep -oE '[0-9]+' || true)
NAME=$(grep -m1 'versionName = ' "$GRADLE" | grep -oE '"[^"]+"' | tr -d '"' || true)
[ -n "$CODE" ] && [ -n "$NAME" ] || { echo "✗ 读不到 versionCode/versionName"; exit 1; }
echo "→ 版本 $NAME ($CODE)  平台 $PLATFORM  仓库 $REPO"

# 提醒：别用同一个 versionCode 发两次，否则老用户永远收不到更新
if [ -f ".debug/last_release_code" ]; then
  LAST=$(cat .debug/last_release_code)
  if [ "$LAST" = "$CODE" ]; then
    echo "! versionCode 还是 $CODE，与上次发版相同。确认要继续？（Ctrl-C 中断）"
    sleep 3
  fi
fi

# ---------- 1. 编译 ----------
echo "→ 编译 release…"
# 精简环境变量（兼容 Windows Git Bash 避免 xargs: environment is too large，且不在 Linux 上触发未定义变量报错）
GRADLE_ENV=(
  "HOME=${HOME:-}"
  "PATH=$PATH"
)
[ -n "${USERPROFILE:-}" ] && GRADLE_ENV+=("USERPROFILE=$USERPROFILE")
[ -n "${SYSTEMROOT:-}" ] && GRADLE_ENV+=("SYSTEMROOT=$SYSTEMROOT")
[ -n "${JAVA_HOME:-}" ] && GRADLE_ENV+=("JAVA_HOME=$JAVA_HOME")
[ -n "${ANDROID_HOME:-}" ] && GRADLE_ENV+=("ANDROID_HOME=$ANDROID_HOME")
[ -n "${ANDROID_SDK_ROOT:-}" ] && GRADLE_ENV+=("ANDROID_SDK_ROOT=$ANDROID_SDK_ROOT")
[ -n "${GRADLE_USER_HOME:-}" ] && GRADLE_ENV+=("GRADLE_USER_HOME=$GRADLE_USER_HOME")
[ -n "${LANG:-}" ] && GRADLE_ENV+=("LANG=$LANG")

env -i "${GRADLE_ENV[@]}" bash ./gradlew assembleRelease --console=plain
[ -f "$APK" ] || { echo "✗ 编译失败，没有产出 $APK"; exit 1; }

# ---------- 2. 校验签名 ----------
# 发版包的证书必须和 keystore/aiime-release.jks 一致。
# 换了电脑、忘了拷 keystore、或者退回了 debug 签名，都会在这里被拦住——
# 否则发出去的包老用户一律 INSTALL_FAILED_UPDATE_INCOMPATIBLE（Flyme 显示「安装包无效或不兼容」）。
echo "→ 校验签名…"
EXP_SHA="${EXPECTED_CERT_SHA256:-8d7abb84824723d74f7ef1901da647416fc6da7cad27f6d50e8933e5d03fa5e0}"
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/AndroidSdk}}"
BT=$(ls -d "$SDK_ROOT"/build-tools/* 2>/dev/null | sort -V | tail -1 || true)
AS=""
[ -n "${BT:-}" ] && [ -f "$BT/apksigner" ] && AS="$BT/apksigner"
[ -z "$AS" ] && [ -n "${BT:-}" ] && [ -f "$BT/apksigner.bat" ] && AS="$BT/apksigner.bat"
[ -n "$AS" ] || { echo "✗ 找不到 apksigner（build-tools 目录：${BT:-未找到}）"; exit 1; }

CERTS=$("$AS" verify --print-certs "$APK" 2>&1 | tr -d '\r')
ACT_SHA=$(printf '%s\n' "$CERTS" | grep -m1 'SHA-256 digest' | grep -oE '[0-9a-f]{64}' || true)
DN=$(printf '%s\n' "$CERTS" | grep -m1 'certificate DN' | sed 's/.*DN: //' || true)
echo "  证书: ${DN:-未知}"
echo "  SHA-256: ${ACT_SHA:-未取到}"
if [ "$ACT_SHA" != "$EXP_SHA" ]; then
  cat <<EOF
✗ 签名证书不匹配，已中止发版。
  期望: $EXP_SHA
  实际: ${ACT_SHA:-未取到}
原因多半是：换电脑没拷 keystore/aiime-release.jks 与 local.properties 里的密码，
或者被人改成了 debug 签名。这样发出去老用户一定装不上。
EOF
  exit 1
fi
echo "  ✓ 与正式证书一致"

# ---------- 3. 重命名产物（附件统一叫 qingyu_type_v<版本>.apk） ----------
DIST="build/qingyu_type_v$NAME.apk"
mkdir -p build
cp -f "$APK" "$DIST"
echo "→ 产物：$DIST"

# ---------- 3.1 说明（不放 versionCode/sha256，技术字段不进发行说明） ----------
# NOTE 里的换行、「；」都算一条功能点的分隔符，统一整理成「1. xx / 2. yy」一行一条，
# 已经带序号的去掉原序号再重排。客户端弹窗也会再整理一遍，双保险。
NOTES=$(RELEASE_NOTE="$NOTE" "$PY" -c 'import os,re
raw=os.environ.get("RELEASE_NOTE","")
items=[]
for part in re.split(r"[；;]+ *|\n+", raw):
    p=re.sub(r"[ \t\u3000]+"," ",part).strip()
    p=re.sub(r"^\s*(?:[（(]?\d{1,2}[)）.、:：]|[-*+·•])\s*","",p).strip()
    p=p.rstrip("。；;，, ").strip()
    if p: items.append(p)
if len(items)==1: print(items[0])
elif items: print("\n".join(f"{i+1}. {s}" for i,s in enumerate(items)))
else: print("常规更新。")')
[ -n "${NOTES:-}" ] || NOTES="${NOTE:-常规更新。}"
SIZE=$(stat -c %s "$DIST" 2>/dev/null || echo 0)
HASH=$(sha256sum "$DIST" | cut -d' ' -f1)
OUT="build/release-notes-v$NAME.md"
mkdir -p build
cat >"$OUT" <<EOF
## 轻语输入法 v$NAME

${NOTES}

安装包大小：$(awk -v s="$SIZE" 'BEGIN{printf "%.1f MB", s/1048576}')
EOF
echo "→ 说明文件：$OUT"
echo "  sha256 $HASH"
mkdir -p .debug && echo "$CODE" >.debug/last_release_code

# ---------- 3.2 更新清单 update.json ----------
# 客户端第一版本源读 GitHub（或 Gitee）的 raw 静态 JSON，不占 API 配额：
#   https://raw.githubusercontent.com/<repo>/master/update.json
# 只在「发行版附件上传完之后」提交它，否则客户端会拿到新版号但下载 404。
"$PY" - "$CODE" "$NAME" "$WEB_BASE" "$REPO" "$OUT" "$SIZE" "$HASH" <<'PY'
import json, os, sys
code, name, web_base, repo, notes, size, sha = sys.argv[1:8]
data = {
    "versionCode": int(code),
    "versionName": name,
    "apkUrl": f"{web_base}/{repo}/releases/download/v{name}/qingyu_type_v{name}.apk",
    "changelog": open(notes, encoding="utf-8").read().split("\n", 2)[2].rsplit("安装包大小", 1)[0].strip(),
    "sha256": sha,
    "size": int(size),
}
os.makedirs("build", exist_ok=True)
with open("build/update.json", "w", encoding="utf-8", newline="\n") as f:
    json.dump(data, f, ensure_ascii=False, indent=2)
    f.write("\n")
PY
echo "→ 版本清单草案：build/update.json（发布完附件后再提交到 master）"

# ---------- 4. 发布 ----------
if [ "$PUBLISH" -eq 0 ]; then
  cat <<EOF

手动发布步骤（约 1 分钟）：
  1. 打开 $WEB_BASE/$REPO/releases/new
  2. 标签填 v$NAME，标题填 v$NAME，说明粘贴 $OUT 的内容
  3. 附件上传 $DIST
  4. 发布
  5. 附件确认可下载后，把清单提交进 master：
       cp build/update.json update.json
       git commit -am "chore(release): update.json 指向 v$NAME" && git push origin master
     （顺序不能反——客户端第一源就是 raw 的 update.json，附件没传完会下载 404）

注意：仓库同时存放源码和发行版，tag 打在 master 上。
EOF
  exit 0
fi

if [ "$PLATFORM" = "github" ]; then
  TOKEN="${GITHUB_TOKEN:-${GH_TOKEN:-}}"
  [ -n "$TOKEN" ] || { echo "✗ 没有 GITHUB_TOKEN / GH_TOKEN，无法自动发布到 GitHub"; exit 1; }
  echo "→ 创建 GitHub 发行版…"
  BODY=$("$PY" - "v$NAME" "$OUT" <<'PY'
import json, sys
tag, notes = sys.argv[1], sys.argv[2]
print(json.dumps({
    "tag_name": tag,
    "name": tag,
    "body": open(notes, encoding="utf-8").read(),
    "target_commitish": "master",
    "prerelease": False,
}, ensure_ascii=False))
PY
  )
  RESP=$(curl -fsSL -X POST "https://api.github.com/repos/$REPO/releases" \
    -H "Accept: application/vnd.github+json" \
    -H "Authorization: Bearer $TOKEN" \
    -H "Content-Type: application/json" \
    -d "$BODY")
  UPLOAD_URL=$(printf '%s' "$RESP" | "$PY" -c 'import json,re,sys; u=json.load(sys.stdin).get("upload_url",""); print(re.sub(r"\{[^}]*\}$","",u))')
  [ -n "$UPLOAD_URL" ] || { echo "✗ 建 GitHub 发行版失败：$RESP"; exit 1; }

  ASSET_NAME="$(basename "$DIST")"
  echo "→ 上传附件 $DIST（约 $(awk -v s="$SIZE" 'BEGIN{printf "%.0f", s/1048576}') MB）…"
  UPLOAD_RAW=$(curl -fsSL -X POST "${UPLOAD_URL}?name=${ASSET_NAME}" \
    -H "Accept: application/vnd.github+json" \
    -H "Authorization: Bearer $TOKEN" \
    -H "Content-Type: application/vnd.android.package-archive" \
    --data-binary "@$DIST" \
    -w "\n%{http_code}")
  HTTP_CODE=$(printf '%s\n' "$UPLOAD_RAW" | tail -n1)
  if ! [[ "$HTTP_CODE" =~ ^2[0-9][0-9]$ ]]; then
    echo "✗ 上传附件失败（HTTP ${HTTP_CODE}）："
    printf '%s\n' "$UPLOAD_RAW" | sed '$d' | head -c 500
    echo
    exit 1
  fi
  printf '%s\n' "$UPLOAD_RAW" | sed '$d' | head -c 300
  echo
else
  [ -n "${GITEE_TOKEN:-}" ] || { echo "✗ 没有 GITEE_TOKEN，无法自动发布到 Gitee"; exit 1; }
  echo "→ 创建 Gitee 发行版…"
  BODY=$("$PY" - "$GITEE_TOKEN" "v$NAME" "$OUT" <<'PY'
import json, sys
token, tag, notes = sys.argv[1], sys.argv[2], sys.argv[3]
print(json.dumps({
    "access_token": token,
    "tag_name": tag,
    "name": tag,
    "body": open(notes, encoding="utf-8").read(),
    "target_commitish": "master",
    "prerelease": False,
}, ensure_ascii=False))
PY
  )
  RESP=$(curl -fsSL -X POST "https://gitee.com/api/v5/repos/$REPO/releases" \
    -H "Content-Type: application/json;charset=UTF-8" \
    -d "$BODY")
  ID=$(printf '%s' "$RESP" | "$PY" -c 'import json,sys; print(json.load(sys.stdin).get("id",""))')
  [ -n "$ID" ] || { echo "✗ 建 Gitee 发行版失败：$RESP"; exit 1; }

  echo "→ 上传附件 $DIST（约 $(awk -v s="$SIZE" 'BEGIN{printf "%.0f", s/1048576}') MB）…"
  UPLOAD_RAW=$(curl -fsSL -X POST "https://gitee.com/api/v5/repos/$REPO/releases/$ID/attach_files" \
    -F "access_token=$GITEE_TOKEN" \
    -F "file=@$DIST" \
    -w "\n%{http_code}")
  HTTP_CODE=$(printf '%s\n' "$UPLOAD_RAW" | tail -n1)
  if ! [[ "$HTTP_CODE" =~ ^2[0-9][0-9]$ ]]; then
    echo "✗ 上传附件失败（HTTP ${HTTP_CODE}）："
    printf '%s\n' "$UPLOAD_RAW" | sed '$d' | head -c 500
    echo
    exit 1
  fi
  printf '%s\n' "$UPLOAD_RAW" | sed '$d' | head -c 300
  echo
fi

echo "✓ 已发布 $WEB_BASE/$REPO/releases/tag/v$NAME"
echo "  客户端下次检查更新时（12 小时节流，设置页可手动检查）会提示新版本"
echo
echo "最后一步（必做，否则客户端更新源仍是旧版本号）："
echo "  cp build/update.json update.json"
echo "  git add update.json && git commit -m \"chore(release): update.json 指向 v$NAME\" && git push origin master"
