#!/usr/bin/env bash
# ==================================================================
# Worker 离线验证（2026-11-30 方案 A）
#
# ⚠️ 不停服务。用**目标运行账号**验证 Worker 可正常工作。
#
# 输入协议（已核对 build-worker.mjs 第 16 行）：
#   stdin -> { sourceCode, redlinesPath }     ← 是 sourceCode 不是 source
#   stdout -> { ok, contentHash?, code?, errors? }
#
# 红线规则（redlines.json bannedIdentifiers）：
#   window/document/localStorage/sessionStorage/fetch/XMLHttpRequest/
#   WebSocket/navigator/globalThis/process/require/eval/Function/
#   importScripts/self
# ==================================================================
set -uo pipefail

WORKER_DIR=/opt/schema/staging/accept/worker
RUN_USER=schema-accept
FAILED=0

log() { echo "[$(date '+%F %T')] $*"; }
fail() { log "  ✗ $*"; FAILED=1; }
ok()   { log "  ✓ $*"; }

# 构造请求（字段名 sourceCode）
make_req() {
    python3 -c "
import json, sys
print(json.dumps({'sourceCode': sys.argv[1], 'redlinesPath': sys.argv[2]}))
" "$1" "$WORKER_DIR/redlines.json"
}

run_worker() {
    printf '%s' "$1" | runuser -u "$RUN_USER" -- bash -c \
        "cd '$WORKER_DIR' && node build-worker.mjs" 2>&1
}

log "=== 0. 前置检查 ==="
[ -d "$WORKER_DIR" ] || { log "ERROR: Worker 目录不存在"; exit 1; }
id "$RUN_USER" >/dev/null 2>&1 || { log "ERROR: 账号不存在: $RUN_USER"; exit 1; }
log "  Worker: $WORKER_DIR / 账号: $RUN_USER"

log ""
log "=== 1. 服务账号权限 ==="
runuser -u "$RUN_USER" -- test -r "$WORKER_DIR/build-worker.mjs" \
    && ok "可读 build-worker.mjs" || fail "不可读 build-worker.mjs"
runuser -u "$RUN_USER" -- test -r "$WORKER_DIR/redlines.json" \
    && ok "可读 redlines.json（红线校验必需）" || fail "不可读 redlines.json——红线校验会失败"
runuser -u "$RUN_USER" -- test -x "$WORKER_DIR/node_modules/@esbuild/linux-x64/bin/esbuild" \
    && ok "esbuild 可执行" || fail "esbuild 不可执行"
runuser -u "$RUN_USER" -- test -w "$WORKER_DIR/build-worker.mjs" \
    && fail "服务账号可写 build-worker.mjs（应只读）" || ok "Worker 只读（符合要求）"

log ""
log "=== 2. 依赖加载 ==="
DEP=$(runuser -u "$RUN_USER" -- bash -c "
cd '$WORKER_DIR' || exit 1
node -e '
try { const a=require(\"./node_modules/acorn\"); console.log(\"acorn=\"+(typeof a.parse===\"function\"?\"OK\":\"BAD\")); }
catch(e){ console.log(\"acorn=FAIL\"); }
try { const e=require(\"./node_modules/esbuild\"); console.log(\"esbuild=\"+e.version); }
catch(e){ console.log(\"esbuild=FAIL\"); }
' 2>&1")
echo "$DEP" | sed 's/^/    /'
echo "$DEP" | grep -q 'acorn=OK' || fail "acorn 加载失败"
echo "$DEP" | grep -qE 'esbuild=[0-9]' || fail "esbuild 加载失败"

log ""
log "=== 3. esbuild 原生二进制 ==="
EB=$(runuser -u "$RUN_USER" -- "$WORKER_DIR/node_modules/@esbuild/linux-x64/bin/esbuild" --version 2>&1)
echo "    $EB"
echo "$EB" | grep -qE '^0\.[0-9]+' || fail "esbuild 无法执行"

log ""
log "=== 4. 合法源码 → 必须 ok:true ==="
LEGAL='export default function render(ctx){ const s = ctx.data.title; return { type: "div", children: [s] }; }'
OUT1=$(run_worker "$(make_req "$LEGAL")")
echo "    $(echo "$OUT1" | head -c 300)"
if echo "$OUT1" | grep -q '"ok":true'; then
    ok "编译成功"
    HASH=$(echo "$OUT1" | grep -oE '"contentHash":"[^"]*"' | head -1)
    [ -n "$HASH" ] && log "    $HASH"
elif echo "$OUT1" | grep -q '"ok":false'; then
    fail "编译失败：$(echo "$OUT1" | grep -oE '"code":"[^"]*"' | head -1)"
    echo "$OUT1" | grep -oE '"message":"[^"]*"' | head -3 | sed 's/^/      /'
else
    fail "输出无法判定：$(echo "$OUT1" | head -c 150)"
fi

log ""
log "=== 5. 违规源码（eval）→ 必须被红线拒绝 ==="
ILLEGAL='export default function(){ eval("1+1"); }'
OUT2=$(run_worker "$(make_req "$ILLEGAL")")
echo "    $(echo "$OUT2" | head -c 300)"
if echo "$OUT2" | grep -q '"ok":true'; then
    fail "违规源码竟编译通过——红线未生效"
elif echo "$OUT2" | grep -q '"ok":false'; then
    CODE=$(echo "$OUT2" | grep -oE '"code":"[^"]*"' | head -1)
    case "$CODE" in
        *SECURITY_BLOCKED*|*REDLINE*|*VIOLAT*|*FORBID*|*BANNED*|*SCAN*) ok "被拒绝（$CODE）" ;;
        *CONFIG*) fail "返回配置错误而非红线拒绝（$CODE）" ;;
        *) log "  ⚠ 被拒绝但错误码非典型：$CODE" ;;
    esac
fi

log ""
log "=== 6. 第二个违规样本（document）==="
ILLEGAL2='export default function(){ document.body.innerHTML = "x"; }'
OUT3=$(run_worker "$(make_req "$ILLEGAL2")")
if echo "$OUT3" | grep -q '"ok":false'; then
    ok "document 被拒绝"
else
    fail "document 未被拒绝"
fi

log ""
log "=== 7. 语法错误 → 应报编译错误而非崩溃 ==="
BAD='export default function(){ this is not valid js }'
OUT4=$(run_worker "$(make_req "$BAD")")
echo "    $(echo "$OUT4" | head -c 200)"
if echo "$OUT4" | grep -q '"ok":false'; then
    ok "语法错误被正确报告"
else
    fail "语法错误未按协议返回"
fi

log ""
log "=== 8. 红线规则版本 ==="
python3 -c "
import json
d = json.load(open('$WORKER_DIR/redlines.json'))
print('  formatVersion:', d.get('formatVersion'))
print('  version:', d.get('version'))
print('  banned 数量:', len(d.get('bannedIdentifiers', [])))
" 2>&1

log ""
if [ "$FAILED" = "0" ]; then
    log "=== 结论：Worker 离线验证全部通过 ==="
    exit 0
else
    log "=== 结论：Worker 离线验证失败——不得继续迁移 ==="
    exit 1
fi