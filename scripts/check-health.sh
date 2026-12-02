#!/bin/bash
# =============================================================================
# 筑云 BuildCloud 健康检查
#
# 检查口径说明：
#   不检查 /actuator/health（基座未暴露），而是打一个**必然存在的网关路径**：
#   POST /admin-api/system/auth/login 无 body 时返回 400/401，
#   但**只要服务活着就一定有响应**（不是 000 连接拒绝）。
#   这比只看端口监听更可靠——端口通不代表 Spring 容器就绪。
#
# 用法：bash scripts/check-health.sh
# =============================================================================
cd "$(dirname "$0")/.." || exit 1
mkdir -p logs

PASS=0
FAIL=0
FAILED_SERVICES=""

check() {
  local name=$1 port=$2
  # 用 3 秒超时探测；404/400/401/405 都说明服务活着（只是路径或方法不对）
  local code
  code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 3 \
    -X POST "http://127.0.0.1:$port/admin-api/system/auth/login" 2>/dev/null)

  case "$code" in
    000|"")
      echo "  ❌ $name (:$port)  无法连接"
      FAIL=$((FAIL + 1))
      FAILED_SERVICES="$FAILED_SERVICES $name"
      ;;
    200|400|401|403|404|405)
      echo "  ✅ $name (:$port)  HTTP $code"
      PASS=$((PASS + 1))
      ;;
    5*)
      echo "  ⚠️  $name (:$port)  HTTP $code（服务存活但内部错误）"
      FAIL=$((FAIL + 1))
      FAILED_SERVICES="$FAILED_SERVICES $name"
      ;;
    *)
      echo "  ?  $name (:$port)  HTTP $code"
      PASS=$((PASS + 1))
      ;;
  esac
}

echo "════════════════════════════════════════"
echo "  筑云服务健康检查  $(date '+%Y-%m-%d %H:%M:%S')"
echo "════════════════════════════════════════"
echo ""

check gateway  48080
check system   48081
check infra    48082
check bpm      48083
check project  48084
check material 48085
check report   48086
check ai       48087

echo ""
echo "────────────────────────────────────────"
echo "结果：通过 $PASS / 失败 $FAIL"
if [ -n "$FAILED_SERVICES" ]; then
  echo "失败服务：$FAILED_SERVICES"
fi
echo "────────────────────────────────────────"

echo ""
echo "=== 内存占用 ==="
free -h | head -2

echo ""
echo "=== Java 进程 ==="
ps aux | grep -E "java.*\.jar" | grep -v grep | \
  awk '{printf "  PID %-7s %5.0f MB  %s\n", $2, $6/1024, $NF}' | head -10

echo ""
echo "=== 最慢的启动日志片段（如有失败看这里）==="
for svc in $FAILED_SERVICES; do
  echo "--- $svc ---"
  tail -15 "logs/$svc.out.log" 2>/dev/null | grep -E "ERROR|Exception|Caused by" | head -3 || echo "  （无错误日志）"
done

exit $([ "$FAIL" -eq 0 ] && echo 0 || echo 1)
