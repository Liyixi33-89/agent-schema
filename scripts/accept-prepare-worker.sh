#!/usr/bin/env bash
# ==================================================================
# 准备验收独立 Worker 产物（2026-11-30 方案 A）
#
# ⚠️ 本脚本**不停服务**，在停机前独立执行。
#
# 产物清单（按 A 的完整范围，不只是 build-worker.mjs）：
#   build-worker.mjs
#   package.json
#   redlines.json
#   node_modules/acorn/
#   node_modules/esbuild/
#   node_modules/@esbuild/linux-x64/     ← 含 10.2MB 原生二进制
#   node_modules/.bin/（符号链接）
#   node_modules/.package-lock.json
#
# 来源：生产的 /opt/schema/data/build-worker（已验证依赖完整、平台匹配）
# 落点：/opt/schema/staging/accept/worker（root 管理，服务账号只读）
#
# 可重复执行：已存在且校验通过则跳过。
# ==================================================================
set -euo pipefail

SRC=/opt/schema/data/build-worker
DST=/opt/schema/staging/accept/worker
STAMP=$(date +%Y%m%d-%H%M%S)

log() { echo "[$(date '+%F %T')] $*"; }
die() { log "ERROR: $*"; exit 1; }

[ "$(id -u)" = 0 ] || die "需要 root"

# ---------- 0. 源校验 ----------
log "=== 0. 校验源 Worker 完整性 ==="
[ -d "$SRC" ] || die "源目录不存在: $SRC"
for f in build-worker.mjs package.json redlines.json; do
    [ -f "$SRC/$f" ] || die "源缺文件: $SRC/$f"
    log "  ✓ $f ($(stat -c%s "$SRC/$f") 字节)"
done
for d in acorn esbuild @esbuild/linux-x64; do
    [ -d "$SRC/node_modules/$d" ] || die "源缺依赖: node_modules/$d"
    log "  ✓ node_modules/$d"
done

# 原生二进制平台校验
NATIVE="$SRC/node_modules/@esbuild/linux-x64/bin/esbuild"
[ -x "$NATIVE" ] || die "esbuild 原生程序不可执行: $NATIVE"
log "  ✓ esbuild 原生: $(file -b "$NATIVE" 2>/dev/null | head -c 60)"
log "  ✓ 机器架构: $(uname -m)（需 x86_64）"
[ "$(uname -m)" = "x86_64" ] || die "架构不匹配：esbuild 包是 linux-x64，机器是 $(uname -m)"

# ---------- 1. 已存在则比对 ----------
if [ -d "$DST" ]; then
    log ""
    log "=== 1. 目标已存在，比对差异 ==="
    DIFF=0
    if ! diff -rq "$SRC" "$DST" > /tmp/worker-diff.txt 2>&1; then
        DIFF=1
        log "  存在差异："
        head -10 /tmp/worker-diff.txt | sed 's/^/    /'
    else
        log "  ✓ 与源完全一致（含依赖与原生程序）"
    fi
    if [ "$DIFF" = "0" ]; then
        log "无需更新，退出"
        exit 0
    fi
    log "  备份现有 -> $DST.bak-$STAMP"
    mv "$DST" "$DST.bak-$STAMP"
fi

# ---------- 2. 复制 ----------
log ""
log "=== 2. 复制 Worker 产物 ==="
mkdir -p "$(dirname "$DST")"
cp -a "$SRC" "$DST" || die "复制失败"
log "  已复制（保留硬链接/权限/符号链接）"

# ---------- 3. 权限：root 全权，服务账号只读 ----------
log ""
log "=== 3. 权限设置（root 管理，服务只读）==="
chown -R root:root "$DST"
find "$DST" -type d -exec chmod 755 {} +
find "$DST" -type f -exec chmod 644 {} +
# 原生程序与 .bin 下的脚本保持可执行
[ -f "$DST/node_modules/@esbuild/linux-x64/bin/esbuild" ] && \
    chmod 755 "$DST/node_modules/@esbuild/linux-x64/bin/esbuild"
[ -f "$DST/node_modules/esbuild/bin/esbuild" ] && \
    chmod 755 "$DST/node_modules/esbuild/bin/esbuild"
[ -f "$DST/node_modules/acorn/bin/acorn" ] && \
    chmod 755 "$DST/node_modules/acorn/bin/acorn"
chmod 600 "$DST/redlines.json"   # 红线文件不对外可读
log "  完成"

# ---------- 4. 生成校验和清单 ----------
log ""
log "=== 4. 生成清单 ==="
cd "$DST"
find . -type f -printf '%P\n' | sort | while read -r f; do
    sha256sum "$f" | awk '{print $1"  "$2}'
done > "$DST.manifest.sha256"
chown root:root "$DST.manifest.sha256"
chmod 644 "$DST.manifest.sha256"
log "  $DST.manifest.sha256（$(wc -l < "$DST.manifest.sha256") 个文件）"

# ---------- 5. 汇总 ----------
log ""
log "=== 5. 汇总 ==="
echo "  目录: $DST"
echo "  总大小: $(du -sh "$DST" | cut -f1)"
echo "  文件数: $(find "$DST" -type f | wc -l)"
echo "  关键文件:"
for f in build-worker.mjs package.json redlines.json; do
    echo "    $(stat -c '%n %s字节 %U:%G %a' "$DST/$f" 2>/dev/null || echo "$f 缺失")"
done
echo "  依赖:"
ls -1 "$DST/node_modules" 2>/dev/null | grep -v '^\.' | sed 's/^/    /'
du -sh "$DST/node_modules"/* 2>/dev/null | sed 's/^/    /'