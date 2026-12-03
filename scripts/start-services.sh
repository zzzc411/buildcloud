#!/bin/bash
# =============================================================================
# 筑云 BuildCloud 服务开关（适配 4核8G 云服务器）
#
# 服务清单、jar 路径、端口、堆大小统一来自 scripts/services.conf —— 本脚本不重复维护。
#
# 为什么按顺序启动并 sleep：
#   服务要向 Nacos 注册、网关要订阅服务列表。Nacos 没就绪时启动服务会失败。
#   gateway 必须先等 system/infra/bpm 起来，否则路由表是空的。
#
# 用法：
#   bash scripts/start-services.sh               # 启动全部（按依赖顺序）
#   bash scripts/start-services.sh material      # 只启动一个（已在跑则跳过）
#   bash scripts/start-services.sh --restart     # 全部重启（先全停再按序起，dev-deploy.sh all 使用）
#   bash scripts/start-services.sh --stop        # 停止全部
#   bash scripts/start-services.sh --status      # 只看状态
#
# 只改了代码想上线 → 用 dev-deploy.sh <模块>，它会先编译再调本脚本重启。
# =============================================================================
set -u

cd "$(dirname "$0")/.." || exit 1
BASE_DIR=$(pwd)

# shellcheck disable=SC1091
. "$(dirname "$0")/services.conf"

export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
JAVA=$JAVA_HOME/bin/java

# 中间件凭据：docker/.env 里的变量必须导出给 Java 子进程。
#
# 踩坑记录（2026-12-04）：这里原先只写 `source docker/.env`，没有 `set -a`。
# source 只把变量放进当前 shell，不导出到子进程环境，于是 Java 进程里
# ${MYSQL_PASSWORD} 解析为空串，bpm 启动直接报：
#   java.sql.SQLException: Access denied for user 'yudao'@'<docker-gateway-ip>' (using password: YES)
# 表现为「端口 120s 未就绪」，但日志里看不出是密码问题。
# set -a 让 source 期间定义的所有变量自动 export。
# shellcheck disable=SC1091
set -a
source docker/.env
set +a

mkdir -p logs

# ---- 统一 JVM 参数（全脚本唯一来源；dev-deploy.sh 通过本脚本启动，因此自动继承）----
# · HeapDumpOnOutOfMemoryError：OOM 时自动转储，事后可分析
# · UseG1GC：低延迟 + 大堆友好（相比 ParallelGC 停顿更短）
# · MaxMetaspaceSize：限制元空间，防止类加载泄漏吃满内存
# · 堆大小按服务分级，见 services.conf 第 4 列（material 448m / ai 512m / report 256m …）
jvm_opts() {
  local heap=$1
  echo "-Xms$(( ${heap%m} / 2 ))m -Xmx$heap \
    -XX:+UseG1GC -XX:MaxGCPauseMillis=200 \
    -XX:MetaspaceSize=96m -XX:MaxMetaspaceSize=192m \
    -Xss512k -XX:MaxDirectMemorySize=128m \
    -XX:+UseStringDeduplication \
    -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=$BASE_DIR/logs \
    -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai"
}

port_listening() {
  ss -tln 2>/dev/null | grep -q ":$1 "
}

stop_one() {
  local name=$1 jar_base=$2
  local pids
  pids=$(pgrep -f "$jar_base" 2>/dev/null || true)
  [ -z "$pids" ] && return 0
  # shellcheck disable=SC2086
  kill $pids 2>/dev/null || true
  for _ in $(seq 1 15); do
    sleep 1
    pgrep -f "$jar_base" > /dev/null 2>&1 || { echo "  [$name] 已停止"; return 0; }
  done
  pkill -9 -f "$jar_base" 2>/dev/null || true
  sleep 1
  echo "  [$name] 已强制停止"
}

stop_all() {
  echo "[停止] 所有 Java 服务..."
  for row in "${SERVICES[@]}"; do
    IFS='|' read -r name pl _port _heap _path _how <<< "$row"
    name=$(echo "$name" | xargs); pl=$(echo "$pl" | xargs)
    stop_one "$name" "$(basename "$(service_jar "$name" "$pl")")"
  done
}

start_one() {
  local name=$1 pl=$2 port=$3 heap=$4 jar
  jar=$(service_jar "$name" "$pl")

  if port_listening "$port"; then
    echo "  [$name] 端口 $port 已占用，跳过（如需重启请先 $0 --stop $name）"
    return 0
  fi
  if [ ! -f "$jar" ]; then
    echo "  [$name] ⚠️  jar 不存在：$jar（先跑 dev-deploy.sh $name 编译）"
    return 1
  fi

  echo "  [$name] 启动（port=$port, -Xmx$heap）..."
  # shellcheck disable=SC2046
  nohup $JAVA $(jvm_opts "$heap") -jar "$jar" \
    --spring.profiles.active=local \
    > "logs/$name.out.log" 2>&1 &
  echo "  [$name] PID=$!"
}

wait_port() {
  local name=$1 port=$2 timeout=${3:-120}
  local i=0
  while [ $i -lt "$timeout" ]; do
    port_listening "$port" && { echo "  [$name] ✅ 端口就绪（${i}s）"; return 0; }
    sleep 1
    i=$((i + 1))
  done
  echo "  [$name] ❌ ${timeout}s 内端口未就绪，看 logs/$name.out.log"
  return 1
}

start_matching() {
  local pattern=$1
  for row in "${SERVICES[@]}"; do
    IFS='|' read -r name pl port heap _path _how <<< "$row"
    name=$(echo "$name" | xargs); pl=$(echo "$pl" | xargs)
    port=$(echo "$port" | xargs); heap=$(echo "$heap" | xargs)
    case "$name" in
      $pattern)
        start_one "$name" "$pl" "$port" "$heap"
        wait_port "$name" "$port" 120 || true
        ;;
    esac
  done
}

# ---- 主流程 ----
case "${1:-all}" in
  --stop|stop)
    stop_all
    ;;

  --status|status)
    for row in "${SERVICES[@]}"; do
      IFS='|' read -r name pl port heap _path _how <<< "$row"
      name=$(echo "$name" | xargs); pl=$(echo "$pl" | xargs)
      port=$(echo "$port" | xargs)
      if port_listening "$port"; then
        echo "  ✅ $name (:$port) 运行中"
      else
        echo "  ❌ $name (:$port) 未运行"
      fi
    done
    ;;

  all|--restart)
    [ "$1" = "--restart" ] && { echo "=== 全量重启 ==="; stop_all; sleep 3; }
    echo "=== 启动全部服务（4核8G 分级堆，清单见 scripts/services.conf）==="
    echo ""

    # 阶段 1：基座 system 先起（其他服务依赖它的权限/字典）
    echo "[阶段1] 基座服务"
    start_matching "system"
    start_matching "infra"
    start_matching "bpm"
    sleep 25

    # 阶段 2：网关（必须在基座之后，否则路由表为空）
    echo ""
    echo "[阶段2] 网关"
    start_matching "gateway"

    # 阶段 3：自研服务
    echo ""
    echo "[阶段3] 自研服务"
    for row in "${SERVICES[@]}"; do
      IFS='|' read -r name pl port heap _path _how <<< "$row"
      name=$(echo "$name" | xargs); pl=$(echo "$pl" | xargs)
      port=$(echo "$port" | xargs); heap=$(echo "$heap" | xargs)
      case "$name" in
        project|material|report|ai)
          start_one "$name" "$pl" "$port" "$heap"
          sleep 12
          ;;
      esac
    done

    echo ""
    echo "=== 全部已启动，30 秒后执行健康检查（按响应体 code 判定）==="
    sleep 30
    bash scripts/check-health.sh
    ;;

  gateway|system|infra|bpm|project|material|report|ai)
    start_matching "$1"
    ;;

  *)
    echo "用法：$0 [all|--restart|--stop|--status|gateway|system|infra|bpm|project|material|report|ai]"
    exit 1
    ;;
esac
