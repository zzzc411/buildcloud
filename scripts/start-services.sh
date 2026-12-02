#!/bin/bash
# =============================================================================
# 筑云 BuildCloud 服务启动脚本（适配 4核8G 云服务器）
#
# 为什么每个服务只给 384M 堆：
#   8 个服务 × 384M ≈ 3.0GB，加中间件 2.5GB + 系统 0.5GB ≈ 6.0GB，
#   留 1.5GB 余量给 PageCache 和突发。设 512M 会挤爆（8×512=4GB）。
#
# 为什么按顺序启动并 sleep：
#   服务要向 Nacos 注册、网关要订阅服务列表。Nacos 没就绪时启动服务会失败。
#   gateway 必须先等 system/infra/bpm 起来，否则路由表是空的。
#
# 用法：
#   bash scripts/start-all.sh              # 启动全部
#   bash scripts/start-all.sh system       # 只启动 system
#   bash scripts/start-all.sh --stop       # 停止全部
# =============================================================================
set -u

cd "$(dirname "$0")/.." || exit 1
BASE_DIR=$(pwd)

export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
JAVA=$JAVA_HOME/bin/java

# shellcheck disable=SC1091
source docker/.env

mkdir -p logs

# ---- 统一 JVM 参数 ----
# · HeapDumpOnOutOfMemoryError：OOM 时自动转储，事后可分析
# · UseG1GC：低延迟 + 大堆友好（相比 ParallelGC 停顿更短）
# · MaxMetaspaceSize：限制元空间，防止类加载泄漏吃满内存
JVM_OPTS="-Xms256m -Xmx384m
  -XX:+UseG1GC
  -XX:MaxGCPauseMillis=200
  -XX:MetaspaceSize=96m -XX:MaxMetaspaceSize=256m
  -XX:+HeapDumpOnOutOfMemoryError
  -XX:HeapDumpPath=$BASE_DIR/logs
  -Dfile.encoding=UTF-8
  -Duser.timezone=Asia/Shanghai"

# 服务定义：名称|jar 路径|端口
SERVICES=(
  "system|yudao-module-system/yudao-module-system-server/target/yudao-module-system-server.jar|48081"
  "infra|yudao-module-infra/yudao-module-infra-server/target/yudao-module-infra-server.jar|48082"
  "bpm|yudao-module-bpm/yudao-module-bpm-server/target/yudao-module-bpm-server.jar|48083"
  "gateway|yudao-gateway/target/yudao-gateway.jar|48080"
  "project|buildcloud-module-project/buildcloud-module-project-server/target/buildcloud-module-project-server.jar|48084"
  "material|buildcloud-module-material/buildcloud-module-material-server/target/buildcloud-module-material-server.jar|48085"
  "report|buildcloud-module-report/buildcloud-module-report-server/target/buildcloud-module-report-server.jar|48086"
  "ai|buildcloud-module-ai/buildcloud-module-ai-server/target/buildcloud-module-ai-server.jar|48087"
)

port_listening() {
  lsof -Pi :"$1" -sTCP:LISTEN -t >/dev/null 2>&1
}

stop_all() {
  echo "[停止] 所有 Java 服务..."
  pkill -f "buildcloud-module-(project|material|report|ai)" 2>/dev/null || true
  pkill -f "yudao-(gateway|module-system|module-infra|module-bpm)" 2>/dev/null || true
  sleep 3
  echo "[停止] 完成"
}

start_one() {
  local name=$1 jar=$2 port=$3

  if port_listening "$port"; then
    echo "  [$name] 端口 $port 已占用，跳过"
    return
  fi

  # 等待 jar 存在（首次编译时可能还没生成）
  if [ ! -f "$jar" ]; then
    echo "  [$name] ⚠️  jar 不存在：$jar"
    return
  fi

  echo "  [$name] 启动（port=$port）..."
  nohup $JAVA $JVM_OPTS -jar "$jar" \
    --spring.profiles.active=local \
    > "logs/$name.out.log" 2>&1 &
  echo "  [$name] PID=$!"
}

wait_port() {
  local name=$1 port=$2 timeout=${3:-90}
  local i=0
  while [ $i -lt $timeout ]; do
    if port_listening "$port"; then
      echo "  [$name] ✅ 已就绪（${i}s）"
      return 0
    fi
    sleep 1
    i=$((i + 1))
  done
  echo "  [$name] ❌ 超时未就绪（${timeout}s），看 logs/$name.out.log"
  return 1
}

# ---- 主流程 ----
case "${1:-all}" in
  --stop|stop)
    stop_all
    exit 0
    ;;
  all)
    echo "=== 启动全部服务（4核8G 优化配置）==="
    echo "JVM: $JVM_OPTS"
    echo ""

    # 阶段 1：基座核心（system 是其他服务的权限依赖）
    echo "[阶段1] 基座服务"
    IFS='|' read -r n j p <<< "${SERVICES[0]}"; start_one "$n" "$j" "$p"
    wait_port "$n" "$p" 120 || true

    IFS='|' read -r n j p <<< "${SERVICES[1]}"; start_one "$n" "$j" "$p"
    IFS='|' read -r n j p <<< "${SERVICES[2]}"; start_one "$n" "$j" "$p"
    sleep 25

    # 阶段 2：网关（必须在基座之后）
    echo ""
    echo "[阶段2] 网关"
    IFS='|' read -r n j p <<< "${SERVICES[3]}"; start_one "$n" "$j" "$p"
    wait_port "$n" "$p" 90 || true

    # 阶段 3：自研服务
    echo ""
    echo "[阶段3] 自研服务"
    for i in 4 5 6 7; do
      IFS='|' read -r n j p <<< "${SERVICES[$i]}"
      start_one "$n" "$j" "$p"
      sleep 12
    done

    echo ""
    echo "=== 全部已启动，30 秒后执行健康检查 ==="
    sleep 30
    bash scripts/check-health.sh
    ;;
  
  # 单个服务启动
  system|infra|bpm|gateway|project|material|report|ai)
    for svc in "${SERVICES[@]}"; do
      IFS='|' read -r n j p <<< "$svc"
      if [ "$n" = "$1" ]; then
        start_one "$n" "$j" "$p"
        wait_port "$n" "$p" 120 || true
        exit 0
      fi
    done
    ;;
  *)
    echo "用法：$0 [all|system|infra|bpm|gateway|project|material|report|ai|--stop]"
    exit 1
    ;;
esac
