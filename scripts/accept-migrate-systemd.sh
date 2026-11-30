#!/usr/bin/env bash
# ==================================================================
# 验收服务迁移：裸 java → systemd（方案 A，2026-11-30）
#
# ⚠️ 中断窗口申请：5 分钟（含启动 + 探针 + 基本接口检查）
# ⚠️ 本脚本执行前，务必已跑通：
#      bash /root/prepare-worker.sh      # Worker 产物就绪
#      bash /root/verify-worker-offline.sh  # 用服务账号离线验证通过
#
# 本脚本职责（都在停机窗口内）：
#   1. 建账号 / 目录 / 配置
#   2. 安装 systemd 单元
#   3. 停止旧进程          ← 从这里开始中断
#   4. systemd 启动
#   5. 验证（探针 + 三入口 + 监听地址）
#
# 失败或超窗口 → 立即回滚（bash /opt/schema/schema-accept-migrate-rollback.sh）
# ==================================================================
set -euo pipefail

ROOT=/opt/schema/staging/accept
UNIT=schema-platform-accept.service
UNIT_SRC=/tmp/schema-platform-accept.service
SCRIPT_NEW=/tmp/ra-new.sh
SCRIPT_OLD=/opt/schema/schema-release-accept.sh
BACKUP_DIR=/opt/schema/backups/accept-migrate-$(date +%Y%m%d-%H%M%S)
PORT=18081
RUN_USER=schema-accept

log() { echo "[$(date '+%F %T')] $*"; }
die() { log "ERROR: $*"; log "→ 回滚: bash /opt/schema/schema-accept-migrate-rollback.sh $BACKUP_DIR"; exit 1; }

[ "$(id -u)" = 0 ] || die "需要 root"

mkdir -p "$BACKUP_DIR"
log "备份目录: $BACKUP_DIR"

# ==================================================================
# 停机前预检（不通过就不进入停机）
# ==================================================================
log ""
log "=== 0. 停机前预检 ==="
[ -d "$ROOT/worker" ] || die "Worker 产物未准备（先跑 prepare-worker.sh）"
[ -f "$ROOT/worker/build-worker.mjs" ] || die "Worker 缺 build-worker.mjs"
[ -x "$ROOT/worker/node_modules/@esbuild/linux-x64/bin/esbuild" ] || die "Worker 缺 esbuild 原生程序"
[ -f "$UNIT_SRC" ] || die "单元文件不存在: $UNIT_SRC"
[ -f "$SCRIPT_NEW" ] || die "新发布脚本不存在: $SCRIPT_NEW"
bash -n "$SCRIPT_NEW" || die "新发布脚本语法错误"
log "  ✓ Worker 产物就绪"
log "  ✓ 单元与脚本就绪"

OLD_PID=$(ss -lntp 2>/dev/null | grep ":$PORT " | grep -oP 'pid=\K[0-9]+' | head -1 || true)
log "  当前进程 PID: ${OLD_PID:-无}"

# ==================================================================
# 1. 账号
# ==================================================================
log ""
log "=== 1. 运行账号 ==="
if id "$RUN_USER" >/dev/null 2>&1; then
    log "  已存在，跳过"
else
    useradd --system --no-create-home --shell /usr/sbin/nologin "$RUN_USER" || die "创建账号失败"
    log "  已创建 $RUN_USER"
fi

# ==================================================================
# 2. 目录（持久数据 + 日志）
# ==================================================================
log ""
log "=== 2. 目录 ==="

# 持久数据目录：artifact 与 file 存储落这里，切版本不丢
mkdir -p "$ROOT/data/artifacts" "$ROOT/data/files" "$ROOT/logs"
chown -R "$RUN_USER:$RUN_USER" "$ROOT/data" "$ROOT/logs"
chmod 750 "$ROOT/data" "$ROOT/data/artifacts" "$ROOT/data/files" "$ROOT/logs"
log "  $ROOT/data/{artifacts,files}  $RUN_USER:$RUN_USER 750"
log "  $ROOT/logs                 $RUN_USER:$RUN_USER 750"

# Worker 目录：root 管理，服务只读
if [ -d "$ROOT/worker" ]; then
    chown -R root:root "$ROOT/worker"
    log "  $ROOT/worker               root:root（服务只读）"
fi

# ==================================================================
# 3. 配置文件
# ==================================================================
log ""
log "=== 3. 配置 ==="
CUR_VER=$(basename "$(readlink -f "$ROOT/current")" 2>/dev/null || echo unknown)
if [ ! -f "$ROOT/version.env" ]; then
    printf 'APP_VERSION=%s\nGIT_COMMIT=%s\n' "$CUR_VER" "$CUR_VER" > "$ROOT/version.env"
    chmod 644 "$ROOT/version.env"
    log "  version.env 已建（$CUR_VER）"
else
    log "  version.env 已存在"
fi

if [ ! -f /etc/schema-accept.env ]; then
    cat > /etc/schema-accept.env <<'ENVEOF'
# 验收服务环境配置（2026-11-30）
# ⚠️ root:root 600——含数据库口令，不得放宽
DB_URL=jdbc:postgresql://127.0.0.1:5432/schema_acceptance
DB_USER=schema_accept
DB_PASS=schema_accept_only_2026
FLOWABLE_ENABLED=true
ENVEOF
    chmod 600 /etc/schema-accept.env
    chown root:root /etc/schema-accept.env
    log "  /etc/schema-accept.env 已建（600）"
else
    log "  /etc/schema-accept.env 已存在"
fi

# ==================================================================
# 4. 安装单元 + 更新发布脚本
# ==================================================================
log ""
log "=== 4. 安装单元与发布脚本 ==="
install -o root -g root -m 644 "$UNIT_SRC" "/etc/systemd/system/$UNIT"
systemctl daemon-reload
log "  已安装 $UNIT"

cp "$SCRIPT_OLD" "$BACKUP_DIR/schema-release-accept.sh.bak"
install -o root -g root -m 750 "$SCRIPT_NEW" "$SCRIPT_OLD"
log "  发布脚本已更新（备份在 $BACKUP_DIR）"

# ==================================================================
# ★★★ 从这里开始服务中断 ★★★
# ==================================================================
WINDOW_START=$(date +%s)
log ""
log "=== 5. 停止旧进程（服务开始中断）==="
if [ -n "$OLD_PID" ]; then
    if [ -n "$OLD_PID" ]; then
        tr '\0' '\n' < "/proc/$OLD_PID/cmdline" > "$BACKUP_DIR/old-cmdline.txt" 2>/dev/null || true
        readlink "/proc/$OLD_PID/cwd" > "$BACKUP_DIR/old-cwd.txt" 2>/dev/null || true
    fi
    log "  停止 PID $OLD_PID（SIGTERM）"
    kill "$OLD_PID" 2>/dev/null || true
    for i in $(seq 1 25); do
        ss -lntp 2>/dev/null | grep -q ":$PORT " || break
        sleep 2
    done
    if ss -lntp 2>/dev/null | grep -q ":$PORT "; then
        log "  优雅停止超时，SIGKILL"
        P=$(ss -lntp 2>/dev/null | grep ":$PORT " | grep -oP 'pid=\K[0-9]+' | head -1 || true)
        [ -n "$P" ] && kill -9 "$P" 2>/dev/null || true
        sleep 2
    fi
fi
ss -lntp 2>/dev/null | grep -q ":$PORT " && die "端口仍被占用"
log "  端口已释放（耗时 $(( $(date +%s) - WINDOW_START ))s）"

# ==================================================================
# 6. 启动
# ==================================================================
log ""
log "=== 6. systemd 启动 ==="
systemctl start "$UNIT" || { journalctl -u "$UNIT" -n 40 --no-pager || true; die "启动失败"; }
log "  已发出启动命令"

# ==================================================================
# 7. 验证（5 分钟窗口内）
# ==================================================================
log ""
log "=== 7. 验证 ==="
READY=0
for i in $(seq 1 50); do   # 50*3=150s，配合 TimeoutStartSec
    if curl -sf -m 5 "http://127.0.0.1:$PORT/internal/health/readiness" > /dev/null 2>&1; then
        READY=1; break
    fi
    sleep 3
done
ELAPSED=$(( $(date +%s) - WINDOW_START ))
log "  就绪判定耗时 ${ELAPSED}s"
if [ "$READY" != "1" ]; then
    journalctl -u "$UNIT" -n 50 --no-pager || true
    die "服务未就绪"
fi
log "  ✓ readiness UP"

echo "  --- 监听地址（必须 127.0.0.1，不能 *）---"
LISTEN=$(ss -lntp | grep ":$PORT " | awk '{print $4}')
echo "    $LISTEN"
case "$LISTEN" in
    127.0.0.1:*) log "  ✓ 仅监听回环" ;;
    *) die "监听地址异常：$LISTEN（应为 127.0.0.1）" ;;
esac

echo "  --- 探针内容 ---"
curl -s -m 5 "http://127.0.0.1:$PORT/internal/health/readiness" | head -c 250 | sed 's/^/    /'
echo ""

echo "  --- 三入口 HTML ---"
ENTRY_FAIL=0
for e in /accept/designer/ /accept/runtime/ /accept/admin/; do
    code=$(curl -s -o /dev/null -w '%{http_code}' -m 10 "http://127.0.0.1$e" || echo 000)
    echo "    $e -> $code"
    [ "$code" = "200" ] || ENTRY_FAIL=1
done
[ "$ENTRY_FAIL" = "0" ] || die "入口 HTML 非 200"

echo "  --- 编译配置生效确认（进程 cmdline）---"
P=$(ss -lntp 2>/dev/null | grep ":$PORT " | grep -oP 'pid=\K[0-9]+' | head -1)
tr '\0' ' ' < "/proc/$P/cmdline" 2>/dev/null | tr ' ' '\n' | grep -E 'worker-dir|artifact-dir|local-dir|server.address' | sed 's/^/    /'

echo "  --- 持久目录可写 ---"
runuser -u "$RUN_USER" -- test -w "$ROOT/data/artifacts" && echo "    ✓ artifacts 可写" || die "artifacts 不可写"
runuser -u "$RUN_USER" -- test -w "$ROOT/data/files" && echo "    ✓ files 可写" || die "files 不可写"

echo "  --- 进程身份 ---"
ps -o pid,user,group,cmd -p "$P" 2>/dev/null | head -3 | cut -c1-120 | sed 's/^/    /'

echo "  --- systemd 状态 ---"
systemctl is-active "$UNIT" | sed 's/^/    active: /'

TOTAL=$(( $(date +%s) - WINDOW_START ))
log ""
log "=== 迁移完成，总中断 ${TOTAL}s（窗口 300s）==="
log "  回滚: bash /opt/schema/schema-accept-migrate-rollback.sh $BACKUP_DIR"
log "  备份: $BACKUP_DIR"