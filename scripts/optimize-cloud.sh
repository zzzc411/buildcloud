#!/bin/bash
# =============================================================================
# 云端优化：释放内存 + 安全加固（W8）
#
# 做三件事：
#   1. 停掉非核心服务（infra / bpm / report），只留 4 个必需服务
#   2. 清理 Docker build cache（省 579MB 磁盘，不占内存但清理更干净）
#   3. 输出优化前后对比
#
# 为什么停 infra/bpm/report 而不是砍 JVM 堆：
#   砍堆会让所有服务都变慢；停服务只影响用不到的功能。
#   演示核心业务（项目/材料）不需要这三个。
#
# 用法：bash scripts/optimize-cloud.sh
# =============================================================================
set -u

echo "===== 优化前 ====="
free -m | awk 'NR==2{printf "内存: 已用 %dMB / 总 %dMB / 可用 %dMB\n", $3, $2, $7}'
echo "运行中的 Java 服务:"
ps aux | grep -E "java.*\.jar" | grep -v grep | sed 's/.*-jar //' | sed 's/ .*//' | sort

echo ""
echo "===== 1. 停止非核心服务（infra / bpm / report）====="
for svc in yudao-module-infra yudao-module-bpm buildcloud-module-report; do
  PIDS=$(pgrep -f "$svc")
  if [ -n "$PIDS" ]; then
    echo "  停止 $svc (PID: $PIDS)"
    # shellcheck disable=SC2086
    kill $PIDS 2>/dev/null
  else
    echo "  $svc 未运行"
  fi
done

echo ""
echo "等待进程退出..."
sleep 8

# 强制清理残留
for svc in yudao-module-infra yudao-module-bpm buildcloud-module-report; do
  PIDS=$(pgrep -f "$svc")
  if [ -n "$PIDS" ]; then
    echo "  强制结束 $svc (PID: $PIDS)"
    # shellcheck disable=SC2086
    kill -9 $PIDS 2>/dev/null
  fi
done
sleep 3

echo ""
echo "===== 2. 清理 Docker build cache ====="
BEFORE=$(df -h / | tail -1 | awk '{print $4}')
docker builder prune -f > /dev/null 2>&1
AFTER=$(df -h / | tail -1 | awk '{print $4}')
echo "  磁盘可用: $BEFORE → $AFTER"

echo ""
echo "===== 3. 触发一次 GC（释放未使用内存回系统）====="
for pid in $(pgrep -f 'yudao-module-system|yudao-gateway|buildcloud-module-project|buildcloud-module-material'); do
  jcmd "$pid" GC.run > /dev/null 2>&1 && echo "  已触发 GC: PID $pid"
done
sleep 3

echo ""
echo "===== 优化后 ====="
free -m | awk 'NR==2{printf "内存: 已用 %dMB / 总 %dMB / 可用 %dMB\n", $3, $2, $7}'
swapon --show 2>/dev/null | tail -1
echo ""
echo "运行中的 Java 服务:"
ps aux | grep -E "java.*\.jar" | grep -v grep | awk '{printf "  PID %-7s RSS=%4dMB  %s\n", $2, int($6/1024), $NF}'

echo ""
echo "===== 健康检查 ====="
# shellcheck disable=SC1091
source ~/buildcloud/docker/.env 2>/dev/null
check() {
  local name=$1 port=$2
  code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 3 -X POST "http://127.0.0.1:$port/admin-api/system/auth/login" 2>/dev/null)
  case "$code" in
    000|"") echo "  ❌ $name (:$port) 无法连接" ;;
    *) echo "  ✅ $name (:$port) HTTP $code" ;;
  esac
}
check gateway  48080
check system   48081
check project  48084
check material 48085
