#!/bin/bash
# =============================================================================
# 修正服务绑定地址（W8）
#
# 【问题】之前给非 gateway 服务加 --server.address=127.0.0.1，导致：
#   · 服务实际监听 127.0.0.1:48082（只有本机能连）
#   · 但注册到 Nacos 的仍是内网 IP 10.1.0.17:48082
#   · 其他服务从 Nacos 拿到 10.1.0.17:48082 → Connection refused
#
# 【正确做法】二选一：
#
#   方案 A（推荐）：绑定 0.0.0.0，靠**云防火墙**限制外部访问
#     · 服务监听 0.0.0.0:48082，Nacos 注册 10.1.0.17:48082 → 匹配 ✅
#     · 公网访问被腾讯云防火墙拦截（只放行 22/80）
#     · 这是 Yudao 基座的默认行为，也是标准做法
#
#   方案 B：绑定 0.0.0.0，但用 Nacos 的 ip 参数指定注册 IP
#     · 复杂且易错，不推荐
#
# 【结论】恢复成方案 A —— 不加 --server.address，用云防火墙做安全边界。
#
# 用法：bash scripts/fix-binding.sh
# =============================================================================
set -u

cd "$(dirname "$0")/.." || exit 1
base=$(pwd)

# shellcheck disable=SC1091
source docker/.env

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

# 通用 JVM 参数
COMMON="-XX:+UseG1GC -XX:MaxGCPauseMillis=200 \
  -XX:MetaspaceSize=96m -XX:MaxMetaspaceSize=192m \
  -Xss512k -XX:MaxDirectMemorySize=128m \
  -XX:+UseStringDeduplication \
  -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=$base/logs \
  -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai"

# 服务：名称|jar|端口|堆
services=(
  "system|yudao-module-system/yudao-module-system-server/target/yudao-module-system-server.jar|48081|384m"
  "infra|yudao-module-infra/yudao-module-infra-server/target/yudao-module-infra-server.jar|48082|256m"
  "gateway|yudao-gateway/target/yudao-gateway.jar|48080|256m"
  "project|buildcloud-module-project/buildcloud-module-project-server/target/buildcloud-module-project-server.jar|48084|384m"
  "material|buildcloud-module-material/buildcloud-module-material-server/target/buildcloud-module-material-server.jar|48085|448m"
)

echo "===== 停止全部服务 ====="
for s in "${services[@]}"; do
  IFS='|' read -r name jar port heap <<< "$s"
  PIDS=$(pgrep -f "$(basename "$jar")")
  if [ -n "$PIDS" ]; then
    # shellcheck disable=SC2086
    kill $PIDS 2>/dev/null && echo "  停止 $name"
  fi
done
sleep 10
for s in "${services[@]}"; do
  IFS='|' read -r name jar port heap <<< "$s"
  PIDS=$(pgrep -f "$(basename "$jar")")
  # shellcheck disable=SC2086
  [ -n "$PIDS" ] && kill -9 $PIDS 2>/dev/null
done
sleep 3
echo "全部已停止"

echo ""
echo "===== 按正确方式重启（绑定 0.0.0.0，不指定 server.address）====="
for s in "${services[@]}"; do
  IFS='|' read -r name jar port heap <<< "$s"
  if [ ! -f "$jar" ]; then
    echo "  [$name] ⚠️ jar 不存在"
    continue
  fi
  # shellcheck disable=SC2086
  nohup $JAVA -Xms$(( ${heap%m} / 2 ))m -Xmx$heap $COMMON \
    -jar "$jar" \
    --spring.profiles.active=local \
    > "logs/$name.out.log" 2>&1 &
  echo "  [$name] PID=$! (-Xmx$heap)"
  sleep 8
done

echo ""
echo "等待全部就绪..."
for i in $(seq 1 180); do
  sleep 1
  ok=0
  for s in "${services[@]}"; do
    IFS='|' read -r name jar port heap <<< "$s"
    ss -tln 2>/dev/null | grep -q ":$port " && ok=$((ok+1))
  done
  if [ $ok -eq ${#services[@]} ]; then
    echo "✅ 全部就绪（${i}s）"
    break
  fi
done

echo ""
echo "===== 验证 Nacos 注册与监听一致 ====="
for svc in system-server infra-server gateway-server buildcloud-project-server buildcloud-material-server; do
  ip=$(curl -s "http://127.0.0.1:8848/nacos/v1/ns/instance/list?serviceName=$svc" 2>/dev/null | grep -oE '"ip":"[^"]+"' | head -1 | cut -d'"' -f4)
  echo "  $svc → 注册IP: ${ip:-未注册}"
done

echo ""
echo "===== 服务监听地址 ====="
ss -tln 2>/dev/null | grep -E ":(48080|48081|48082|48084|48085) " | awk '{print "  " $4}'

echo ""
echo "===== 登录测试 ====="
sleep 15
for target in "127.0.0.1:48080" "127.0.0.1:48081"; do
  code=$(curl -s -X POST "http://$target/admin-api/system/auth/login" \
    -H "Content-Type: application/json" -H "tenant-id: 1" \
    -d '{"username":"admin","password":"admin123"}' 2>/dev/null | grep -oE '"code":[0-9]+' | cut -d: -f2)
  echo "  $target → code=${code:-无响应}"
done

echo ""
free -m | awk 'NR==2{printf "内存: 已用 %dMB / 可用 %dMB\n", $3, $7}'
