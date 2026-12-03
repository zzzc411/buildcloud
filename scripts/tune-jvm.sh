#!/bin/bash
# =============================================================================
# JVM 调优重启（W8）
#
# 核心洞察：JVM 实际内存 ≈ -Xmx × 1.4，多余部分是
#   · Metaspace（Spring 项目 120-180MB，默认无上限）
#   · 线程栈（默认 1MB/线程 × 200 Tomcat 线程 = 200MB）
#   · 直接内存（Netty/NIO，默认等于堆大小）
#   · CodeCache（JIT 产物，默认 240MB 上限）
#
# 本脚本做两件事：
#   1. 用优化后的参数重启 4 个核心服务（省 ~25% 内存）
#   2. 非 gateway 服务只监听 127.0.0.1（安全加固）
#
# 用法：bash scripts/tune-jvm.sh
# =============================================================================
set -u

cd "$(dirname "$0")/.." || exit 1
base=$(pwd)

# shellcheck disable=SC1091
source docker/.env

# 数据库/缓存连接参数（.env 里的变量名是给 Docker Compose 用的，这里要显式映射）
export MYSQL_HOST=127.0.0.1
export MYSQL_PORT=13306
export MYSQL_USER="yudao"
export MYSQL_PASSWORD="$MYSQL_PASSWORD"
export MYSQL_DATABASE="ruoyi-vue-pro"
export REDIS_HOST=127.0.0.1
export REDIS_PORT=16379
export REDIS_PASSWORD="$REDIS_PASSWORD"
export POSTGRES_HOST=127.0.0.1
export POSTGRES_PORT=15432
export POSTGRES_USER="buildcloud"
export POSTGRES_PASSWORD="$POSTGRES_PASSWORD"

export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
JAVA=$JAVA_HOME/bin/java

mkdir -p logs

# ---- 通用调优参数（所有服务共用）----
COMMON_OPTS="
  -XX:+UseG1GC
  -XX:MaxGCPauseMillis=200
  -XX:MetaspaceSize=96m
  -XX:MaxMetaspaceSize=192m
  -Xss512k
  -XX:MaxDirectMemorySize=128m
  -XX:+UseStringDeduplication
  -XX:+HeapDumpOnOutOfMemoryError
  -XX:HeapDumpPath=$base/logs
  -Dfile.encoding=UTF-8
  -Duser.timezone=Asia/Shanghai
"

# 服务定义：名称|jar|端口|堆大小|是否只监听本机
services=(
  "gateway|yudao-gateway/target/yudao-gateway.jar|48080|256m|NO"
  "system|yudao-module-system/yudao-module-system-server/target/yudao-module-system-server.jar|48081|384m|YES"
  "project|buildcloud-module-project/buildcloud-module-project-server/target/buildcloud-module-project-server.jar|48084|384m|YES"
  "material|buildcloud-module-material/buildcloud-module-material-server/target/buildcloud-module-material-server.jar|48085|448m|YES"
)

echo "===== 调优前 ====="
free -m | awk 'NR==2{printf "内存: 已用 %dMB / 可用 %dMB\n", $3, $7}'
ps aux | grep -E "java.*\.jar" | grep -v grep | awk '{printf "  PID %-7s RSS=%4dMB\n", $2, int($6/1024)}'

echo ""
echo "===== 停止现有服务 ====="
for s in "${services[@]}"; do
  IFS='|' read -r name jar port heap bind_local <<< "$s"
  PIDS=$(pgrep -f "$(basename "$jar")")
  if [ -n "$PIDS" ]; then
    echo "  停止 $name (PID: $PIDS)"
    # shellcheck disable=SC2086
    kill $PIDS 2>/dev/null
  fi
done
sleep 10
# 强制清理
for s in "${services[@]}"; do
  IFS='|' read -r name jar port heap bind_local <<< "$s"
  PIDS=$(pgrep -f "$(basename "$jar")")
  # shellcheck disable=SC2086
  [ -n "$PIDS" ] && kill -9 $PIDS 2>/dev/null
done
sleep 3

echo ""
echo "===== 用优化参数重启 ====="
for s in "${services[@]}"; do
  IFS='|' read -r name jar port heap bind_local <<< "$s"

  if [ ! -f "$jar" ]; then
    echo "  [$name] ⚠️ jar 不存在，跳过"
    continue
  fi

  BIND_OPT=""
  if [ "$bind_local" = "YES" ]; then
    BIND_OPT="--server.address=127.0.0.1"
  fi

  # shellcheck disable=SC2086
  nohup $JAVA -Xms$(( ${heap%m} / 2 ))m -Xmx$heap $COMMON_OPTS \
    -jar "$jar" \
    --spring.profiles.active=local \
    $BIND_OPT \
    > "logs/$name.out.log" 2>&1 &

  echo "  [$name] 启动 PID=$! (-Xmx$heap, 监听=$( [ "$bind_local" = "YES" ] && echo "127.0.0.1" || echo "0.0.0.0" ))"
  sleep 3
done

echo ""
echo "等待服务就绪（最多 120 秒）..."
for i in $(seq 1 120); do
  sleep 1
  ok=0
  for s in "${services[@]}"; do
    IFS='|' read -r name jar port heap bind_local <<< "$s"
    ss -tln 2>/dev/null | grep -q ":$port " && ok=$((ok+1))
  done
  if [ $ok -eq ${#services[@]} ]; then
    echo "✅ 全部就绪（${i}s）"
    break
  fi
done

echo ""
echo "===== 调优后 ====="
free -m | awk 'NR==2{printf "内存: 已用 %dMB / 可用 %dMB\n", $3, $7}'
echo ""
echo "各服务内存:"
ps aux | grep -E "java.*\.jar" | grep -v grep | awk '{printf "  PID %-7s RSS=%4dMB  %s\n", $2, int($6/1024), $NF}'

echo ""
echo "===== 端口监听检查（安全加固验证）====="
ss -tln 2>/dev/null | grep -E ":(48080|48081|48084|48085) " | awk '{print "  " $4}'

echo ""
echo "===== 健康检查 ====="
for s in "${services[@]}"; do
  IFS='|' read -r name jar port heap bind_local <<< "$s"
  code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 3 -X POST "http://127.0.0.1:$port/admin-api/system/auth/login" 2>/dev/null)
  if [ "$code" = "000" ]; then
    echo "  ❌ $name (:$port)"
  else
    echo "  ✅ $name (:$port) HTTP $code"
  fi
done
