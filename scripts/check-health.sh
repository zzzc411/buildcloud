#!/bin/bash
# =============================================================================
# 筑云 BuildCloud 健康检查
#
# 为什么不用 /actuator/health：基座未暴露该端点。
# 为什么不能只看 HTTP 码：基座契约下「HTTP 200 + 响应体 code=401」是常见假绿
#   （lessons L2-5 / L3-16），所以判定优先看响应体里有没有 "code"。
#
# 判定口径（服务清单与探测路径来自 scripts/services.conf）：
#   gateway 方式：打网关 POST /admin-api/system/auth/login，要求响应体 code=0
#   direct  方式：直连服务端口，要求「已就绪」——
#                 HTTP 401/403，或响应体含 "code" 的 JSON，均判定通过
#                 HTTP 000（连不上）/ 5xx / Spring 错误页 判定失败
#
# 用法：
#   bash scripts/check-health.sh            # 检查全部
#   bash scripts/check-health.sh material   # 只检查一个
# 退出码：0 全通过，1 有失败
# =============================================================================
cd "$(dirname "$0")/.." || exit 1
# shellcheck disable=SC1091
. "$(dirname "$0")/services.conf"
mkdir -p logs

ONLY="${1:-}"

PASS=0
FAIL=0
FAILED_SERVICES=""

# 统一的「响应体 code」探针：$1=method $2=url；输出 JSON 响应体或空
probe_body() {
  local method=$1 url=$2
  if [ "$method" = "POST" ]; then
    curl -s --max-time 5 -X POST "$url" \
      -H "Content-Type: application/json" -H "tenant-id: 1" \
      -d '{"username":"admin","password":"admin123"}' 2>/dev/null
  else
    curl -s --max-time 5 -X GET "$url" -H "tenant-id: 1" 2>/dev/null
  fi
}

check_one() {
  local name=$1 port=$2 probe=$3 how=$4
  local method="${probe%%:*}"
  local path="${probe#*:}"
  local url="http://127.0.0.1:$port$path"
  local code body
  code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 5 -X "$method" "$url" \
    -H "Content-Type: application/json" -H "tenant-id: 1" 2>/dev/null || echo 000)
  body=$(probe_body "$method" "$url")
  # curl 在连接失败时为空串，统一成 000 便于判定
  [ -z "$code" ] && code=000

  if [ "$how" = "gateway" ]; then
    if echo "$body" | grep -q '"code":0'; then
      echo "  ✅ $name (:$port)  网关链路 code=0"
      PASS=$((PASS + 1))
    else
      echo "  ❌ $name (:$port)  网关链路未返回 code=0（HTTP $code）"
      FAIL=$((FAIL + 1))
      FAILED_SERVICES="$FAILED_SERVICES $name"
    fi
    return
  fi

  case "$code" in
    000|"")
      echo "  ❌ $name (:$port)  无法连接（进程未起或端口未监听）"
      FAIL=$((FAIL + 1)); FAILED_SERVICES="$FAILED_SERVICES $name"
      ;;
    401|403)
      # 安全层拦下 = Controller 已注册，服务已就绪
      echo "  ✅ $name (:$port)  HTTP $code（安全层已生效，服务就绪）"
      PASS=$((PASS + 1))
      ;;
    5*)
      echo "  ❌ $name (:$port)  HTTP $code（进程存活但内部报错）"
      FAIL=$((FAIL + 1)); FAILED_SERVICES="$FAILED_SERVICES $name"
      ;;
    *)
      if echo "$body" | grep -q '"code"'; then
        echo "  ✅ $name (:$port)  HTTP $code，响应体含 code"
        PASS=$((PASS + 1))
      elif echo "$body" | grep -q '^000'; then
        echo "  ❌ $name (:$port)  HTTP 响应码异常（$code），服务未就绪"
        FAIL=$((FAIL + 1)); FAILED_SERVICES="$FAILED_SERVICES $name"
      elif echo "$body" | grep -q '<html'; then
        echo "  ❌ $name (:$port)  HTTP $code，返回 HTML 错误页（未就绪）"
        FAIL=$((FAIL + 1)); FAILED_SERVICES="$FAILED_SERVICES $name"
      elif [ "$code" = "404" ]; then
        echo "  ⚠️  $name (:$port)  HTTP 404 —— 探测路径可能已改（检查 services.conf 第 5 列）"
        FAIL=$((FAIL + 1)); FAILED_SERVICES="$FAILED_SERVICES $name"
      else
        echo "  ❌ $name (:$port)  HTTP $code，响应体不是统一 JSON"
        FAIL=$((FAIL + 1)); FAILED_SERVICES="$FAILED_SERVICES $name"
      fi
      ;;
  esac
}

echo "════════════════════════════════════════"
echo "  筑云服务健康检查  $(date '+%Y-%m-%d %H:%M:%S')"
[ -n "$ONLY" ] && echo "  范围：$ONLY"
echo "════════════════════════════════════════"
echo ""

for row in "${SERVICES[@]}"; do
  IFS='|' read -r name pl port heap probe how <<< "$row"
  name=$(echo "$name" | xargs); port=$(echo "$port" | xargs)
  probe=$(echo "$probe" | xargs | sed 's/ //g'); how=$(echo "$how" | xargs)
  if [ -n "$ONLY" ] && [ "$name" != "$ONLY" ]; then
    continue
  fi
  check_one "$name" "$port" "$probe" "$how"
done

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
echo "=== 失败服务日志片段 ==="
for svc in $FAILED_SERVICES; do
  echo "--- $svc ---"
  tail -50 "logs/$svc.out.log" 2>/dev/null | grep -E "ERROR|Exception|Caused by" | head -3 || echo "  （无错误日志）"
done

exit $([ "$FAIL" -eq 0 ] && echo 0 || echo 1)
