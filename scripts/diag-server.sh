#!/bin/bash
# 服务器现状诊断（W8）

echo "===== 1. 各 Java 服务实际内存 ====="
printf "%-8s %-32s %-10s %-10s\n" "PID" "服务" "Xmx" "实际RSS"
echo "----------------------------------------------------------------------"
for pid in $(pgrep -f '\.jar'); do
  cmdline=$(tr '\0' ' ' < /proc/"$pid"/cmdline 2>/dev/null)
  name=$(echo "$cmdline" | grep -oE '[a-z-]+-server\.jar|yudao-gateway\.jar' | head -1)
  xmx=$(echo "$cmdline" | grep -oE '\-Xmx[0-9]+[mMgG]' | head -1)
  rss=$(awk '/VmRSS/{print int($2/1024)}' /proc/"$pid"/status 2>/dev/null)
  [ -z "$name" ] && name="(未知)"
  [ -z "$xmx" ] && xmx="(未设)"
  printf "%-8s %-32s %-10s %-10s\n" "$pid" "$name" "$xmx" "${rss}MB"
done

echo ""
echo "===== 2. 内存总览 ====="
free -m | awk 'NR==1||NR==2||NR==3'

echo ""
echo "===== 3. 内存 Top 10 进程 ====="
ps aux --sort=-%mem | head -11 | awk '{printf "%-8s %-7s %-10s %s\n", $2, $4"%", int($6/1024)"MB", $11}'

echo ""
echo "===== 4. Docker 容器（镜像 + 端口）====="
docker ps --format "table {{.Names}}\t{{.Image}}\t{{.Ports}}" 2>&1

echo ""
echo "===== 5. 宿主机监听端口（0.0.0.0 = 公网可达）====="
ss -tln 2>/dev/null | grep -E "LISTEN" | awk '{print $4}' | sort -u

echo ""
echo "===== 6. 只有本机可达的端口（127.0.0.1）====="
ss -tln 2>/dev/null | grep -E "LISTEN" | grep "127.0.0.1" | awk '{print $4}' | sort -u

echo ""
echo "===== 7. JVM 版本与 GC 算法 ====="
for pid in $(pgrep -f '\.jar' | head -3); do
  gc=$(tr '\0' ' ' < /proc/"$pid"/cmdline 2>/dev/null | grep -oE 'UseG1GC|UseParallelGC|UseSerialGC|UseZGC' | head -1)
  echo "  PID $pid GC=$gc"
done

echo ""
echo "===== 8. Swap 状态 ====="
swapon --show 2>/dev/null || echo "无 swap"

echo ""
echo "===== 9. 磁盘 ====="
df -h / | tail -1

echo ""
echo "===== 10. Docker 自身占用 ====="
docker system df 2>&1 | head -6
