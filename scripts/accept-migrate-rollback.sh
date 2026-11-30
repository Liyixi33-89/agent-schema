#!/usr/bin/env bash
# ==================================================================
# 验收服务回滚：systemd → 裸 java 进程（2026-11-30）
#
# 用途：迁移后发现 systemd 方案有严重问题时，完整退回原状。
#
# 退回内容：
#   1. 停用并移除 systemd 单元（保留文件副本到备份目录）
#   2. 还原 schema-release-accept.sh
#   3. 按原 cmdline/cwd 用 nohup 重新拉起裸进程
#   4. 验证就绪
#
# 用法：bash /opt/schema/schema-accept-migrate-rollback.sh [备份目录]
#       备份目录默认取最新的 accept-migrate-*
# ==================================================================
set -euo pipefail

ROOT=/opt/schema/staging/accept
UNIT=schema-platform-accept.service
SCRIPT=/opt/schema/schema-release-accept.sh
PORT=18081
BACKUPS_ROOT=/opt/schema/backups

log() { echo "[$(date '+%F %T')] $*"; }
die() { log "ERROR: $*"; exit 1; }

[ "$(id -u)" = 0 ] || die "需要 root"

# 定位备份目录
BK="${1:-}"
if [ -z "$BK" ]; then
    BK=$(ls -1dt "$BACKUPS_ROOT"/accept-migrate-* 2>/dev/null | head -1 || true)
fi
[ -n "$BK" ] && [ -d "$BK" ] || die "找不到迁移备份目录（$BACKUPS_ROOT/accept-migrate-*）"
log "使用备份目录: $BK"

# ==================================================================
# 1. 停用并移除 systemd 单元
# ==================================================================
log ""
log "=== 1. 停用 systemd 单元 ==="
if systemctl list-unit-files 2>/dev/null | grep -q "^$UNIT"; then
    systemctl stop "$UNIT" 2>/dev/null || true
    systemctl disable "$UNIT" 2>/dev/null || true
    cp "/etc/systemd/system/$UNIT" "$BK/$UNIT.removed" 2>/dev/null || true
    rm -f "/etc/systemd/system/$UNIT"
    systemctl daemon-reload
    log "  已移除 $UNIT（副本: $BK/$UNIT.removed）"
else
    log "  单元不存在，跳过"
fi

# 等端口释放
for i in $(seq 1 30); do
    ss -lntp 2>/dev/null | grep -q ":$PORT " || break
    sleep 2
done
if ss -lntp 2>/dev/null | grep -q ":$PORT "; then
    log "  端口仍占用，强制清理"
    for p in $(ss -lntp 2>/dev/null | grep ":$PORT " | grep -oP 'pid=\K[0-9]+' | sort -u); do
        kill -9 "$p" 2>/dev/null || true
    done
    sleep 2
fi

# ==================================================================
# 2. 还原发布脚本
# ==================================================================
log ""
log "=== 2. 还原发布脚本 ==="
if [ -f "$BK/schema-release-accept.sh.bak" ]; then
    install -o root -g root -m 750 "$BK/schema-release-accept.sh.bak" "$SCRIPT"
    log "  已还原 $SCRIPT"
else
    log "  ⚠️ 备份中无原脚本，保留当前版本"
fi

# ==================================================================
# 3. 用原命令重新拉起裸进程
# ==================================================================
log ""
log "=== 3. 启动裸 java 进程 ==="
OLD_CWD=""
[ -f "$BK/old-cwd.txt" ] && OLD_CWD=$(cat "$BK/old-cwd.txt")
[ -n "$OLD_CWD" ] && [ -d "$OLD_CWD" ] || OLD_CWD="$ROOT/current"

cd "$OLD_CWD" || die "无法进入 $OLD_CWD"
[ -f schema-platform.jar ] || die "$OLD_CWD 下无 schema-platform.jar"

CUR_VER=$(basename "$(readlink -f "$ROOT/current")" 2>/dev/null || echo unknown)
mkdir -p "$ROOT/logs"

APP_VERSION="$CUR_VER" GIT_COMMIT="$CUR_VER" \
  FLOWABLE_ENABLED=true \
  nohup /usr/lib/jvm/jre-21-konajdk/bin/java -jar schema-platform.jar \
    --server.port=$PORT \
    --spring.datasource.url='jdbc:postgresql://127.0.0.1:5432/schema_acceptance' \
    --spring.datasource.username=schema_accept \
    --spring.datasource.password='schema_accept_only_2026' \
    --flowable.process.enabled=true \
    > "$ROOT/logs/backend.log" 2>&1 &
log "  已启动 PID=$!"

# ==================================================================
# 4. 验证
# ==================================================================
log ""
log "=== 4. 验证 ==="
READY=0
for i in $(seq 1 60); do
    if curl -sf -m 5 "http://127.0.0.1:$PORT/internal/health/readiness" > /dev/null 2>&1; then
        READY=1; break
    fi
    sleep 3
done
if [ "$READY" = "1" ]; then
    log "  ✓ 就绪探针 UP"
    curl -s -m 5 "http://127.0.0.1:$PORT/internal/health/readiness" | head -c 200 | sed 's/^/    /'
    echo ""
else
    log "  ✗ 未就绪，请检查 $ROOT/logs/backend.log"
    tail -30 "$ROOT/logs/backend.log" 2>/dev/null | sed 's/^/    /' || true
    die "回滚后服务未就绪"
fi

echo ""
echo "  --- 三入口 ---"
for e in /accept/designer/ /accept/runtime/ /accept/admin/; do
    code=$(curl -s -o /dev/null -w '%{http_code}' -m 10 "http://127.0.0.1$e" || echo 000)
    echo "    $e -> $code"
done

log ""
log "=== 回滚完成（已恢复裸 java 进程方式）==="
log "  ⚠️ 注意：裸进程以 root 运行且监听所有地址，仅是临时状态，应尽快重新迁移"