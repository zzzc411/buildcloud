#!/bin/bash
# 内存与性能基准测量（W8）
# 目的：为 JVM 调优文档提供真实数据，不靠估算

echo "========================================="
echo "  内存与性能基准测量  $(date '+%Y-%m-%d %H:%M:%S')"
echo "========================================="

source ~/buildcloud/docker/.env 2>/dev/null

echo ""
echo "===== 1. 系统总览 ====="
echo "CPU: $(nproc) 核"
free -h | sed -n '1,3p'
echo ""
echo "磁盘: $(df -h / | tail -1 | awk '{print $4 " 可用 / " $2}')"

echo ""
echo "===== 2. 各 Java 服务内存明细 ====="
printf "%-40s %-10s %-10s %-10s\n" "服务" "Xmx" "RSS" "放大比"
echo "---------------------------------------------------------------------------"
total_rss=0
for pid in $(pgrep -f '\.jar'); do
  cmdline=$(tr '\0' ' ' < /proc/"$pid"/cmdline 2>/dev/null)
  name=$(echo "$cmdline" | grep -oE '[a-z-]+-server\.jar|yudao-gateway\.jar|nacos-server\.jar' | head -1 | sed 's/\.jar//')
  xmx=$(echo "$cmdline" | grep -oE '\-Xmx[0-9]+[mMgG]' | head -1)
  rss=$(awk '/VmRSS/{print int($2/1024)}' /proc/"$pid"/status 2>/dev/null)
  [ -z "$name" ] && name="(容器内进程)"
  [ -z "$xmx" ] && xmx="-"

  # 计算放大比
  ratio="-"
  if [ "$xmx" != "-" ] && [ -n "$rss" ]; then
    base=$(echo "$xmx" | grep -oE '[0-9]+')
    if [ -n "$base" ] && [ "$base" -gt 0 ]; then
      ratio=$(awk "BEGIN{printf \"%.2fx\", $rss/$base}")
    fi
  fi
  printf "%-40s %-10s %-10s %-10s\n" "$name" "$xmx" "${rss}MB" "$ratio"
  total_rss=$((total_rss + ${rss:-0}))
done
echo "---------------------------------------------------------------------------"
echo "Java 进程合计 RSS: ${total_rss}MB"

echo ""
echo "===== 3. Docker 容器内存 ====="
docker stats --no-stream --format "table {{.Name}}\t{{.MemUsage}}\t{{.CPUPerc}}" 2>&1 | head -12

echo ""
echo "===== 4. Docker 总占用 ====="
docker system df 2>&1 | head -5

echo ""
echo "===== 5. 内存使用构成 ====="
free -m | awk '
NR==2 {
  printf "总内存:   %6d MB\n", $2
  printf "已使用:   %6d MB  (%.1f%%)\n", $3, $3/$2*100
  printf "缓存:     %6d MB\n", $6
  printf "可用:     %6d MB  (%.1f%%)\n", $7, $7/$2*100
}'
swapon --show 2>/dev/null | tail -1

echo ""
echo "===== 6. CPU 负载 ====="
uptime
echo ""
echo "Top 5 CPU 进程:"
ps aux --sort=-%cpu | head -6 | awk 'NR>1{printf "  %-8s %5s%%  %s\n", $2, $3, substr($0, index($0,$11), 60)}'

echo ""
echo "===== 7. 各服务 JVM 堆实际使用（非 -Xmx）====="
for pid in $(pgrep -f 'yudao-module-system|yudao-gateway|buildcloud-module-project|buildcloud-module-material|yudao-module-infra'); do
  name=$(tr '\0' ' ' < /proc/"$pid"/cmdline 2>/dev/null | grep -oE '[a-z-]+-server\.jar|yudao-gateway\.jar' | head -1)
  if [ -n "$name" ]; then
    heap=$(jcmd "$pid" GC.heap_info 2>/dev/null | grep -E "garbage-first heap|total" | head -1 | grep -oE 'used [0-9]+[KMG]' | head -1)
    echo "  $name → $heap"
  fi
done

echo ""
echo "===== 8. GC 统计（判断是否有 GC 压力）====="
for pid in $(pgrep -f 'yudao-module-system|buildcloud-module-material'); do
  name=$(tr '\0' ' ' < /proc/"$pid"/cmdline 2>/dev/null | grep -oE '[a-z-]+-server\.jar' | head -1)
  if [ -n "$name" ]; then
    echo "--- $name ---"
    jstat -gcutil "$pid" 1000 2 2>/dev/null | tail -2
  fi
done
