#!/bin/bash
# =============================================================================
# DSH 云端开发：一条命令完成「拉代码 → 编译 → 重启」
#
# 用法（本地 DSH 执行）：
#   ssh ubuntu@43.139.148.109 "bash ~/buildcloud/scripts/dev-deploy.sh material"
#   ssh ubuntu@43.139.148.109 "bash ~/buildcloud/scripts/dev-deploy.sh project"
#   ssh ubuntu@43.139.148.109 "bash ~/buildcloud/scripts/dev-deploy.sh all"
#
# 参数：
#   material | project | report | ai | system | infra | bpm | gateway
#   all       —— 全量编译（pom.xml 改动后用）
#
# 设计取舍：
#   · 增量编译（-pl <module> -am）而不是全量，2-3 分钟 vs 12 分钟
#   · 编译前不 git pull 也可以（用于本地直接改服务器文件的场景）
#   · 重启只重启目标服务，不影响其他服务
# =============================================================================
set -u

MODULE="${1:-}"
if [ -z "$MODULE" ]; then
  echo "用法：$0 <material|project|report|ai|system|infra|bpm|gateway|all>"
  exit 1
fi

cd ~/buildcloud || exit 1
START_TS=$(date +%s)

# ---- 环境变量 ----
source docker/.env
export MYSQL_HOST=127.0.0.1 MYSQL_PORT=13306 MYSQL_USER=yudao
export MYSQL_PASSWORD="$MYSQL_PASSWORD" MYSQL_DATABASE=ruoyi-vue-pro
export REDIS_HOST=127.0.0.1 REDIS_PORT=16379 REDIS_PASSWORD="$REDIS_PASSWORD"
export POSTGRES_HOST=127.0.0.1 POSTGRES_PORT=15432 POSTGRES_USER=buildcloud
export POSTGRES_PASSWORD="$POSTGRES_PASSWORD"
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export MAVEN_OPTS="-Xmx1200m"

# ---- 模块映射 ----
case "$MODULE" in
  material)
    PL=buildcloud-module-material/buildcloud-module-material-server
    JAR=buildcloud-module-material/buildcloud-module-material-server/target/buildcloud-module-material-server.jar
    PORT=48085
    HEAP=448m
    ;;
  project)
    PL=buildcloud-module-project/buildcloud-module-project-server
    JAR=buildcloud-module-project/buildcloud-module-project-server/target/buildcloud-module-project-server.jar
    PORT=48084
    HEAP=384m
    ;;
  report)
    PL=buildcloud-module-report/buildcloud-module-report-server
    JAR=buildcloud-module-report/buildcloud-module-report-server/target/buildcloud-module-report-server.jar
    PORT=48086
    HEAP=256m
    ;;
  ai)
    PL=buildcloud-module-ai/buildcloud-module-ai-server
    JAR=buildcloud-module-ai/buildcloud-module-ai-server/target/buildcloud-module-ai-server.jar
    PORT=48087
    HEAP=512m
    ;;
  system)
    PL=yudao-module-system/yudao-module-system-server
    JAR=yudao-module-system/yudao-module-system-server/target/yudao-module-system-server.jar
    PORT=48081
    HEAP=384m
    ;;
  infra)
    PL=yudao-module-infra/yudao-module-infra-server
    JAR=yudao-module-infra/yudao-module-infra-server/target/yudao-module-infra-server.jar
    PORT=48082
    HEAP=256m
    ;;
  bpm)
    PL=yudao-module-bpm/yudao-module-bpm-server
    JAR=yudao-module-bpm/yudao-module-bpm-server/target/yudao-module-bpm-server.jar
    PORT=48083
    HEAP=320m
    ;;
  gateway)
    PL=yudao-gateway
    JAR=yudao-gateway/target/yudao-gateway.jar
    PORT=48080
    HEAP=256m
    ;;
  all)
    PL=""
    JAR=""
    PORT=""
    HEAP=""
    ;;
  *)
    echo "❌ 未知模块：$MODULE"
    exit 1
    ;;
esac

echo "════════════════════════════════════════════════"
echo "  云端部署：$MODULE    $(date '+%H:%M:%S')"
echo "════════════════════════════════════════════════"

# ---- 1. 拉取代码（有远程更新时）----
echo ""
echo "[1/4] 拉取代码..."
if git rev-parse --git-dir > /dev/null 2>&1; then
  BRANCH=$(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo main)
  if timeout 20 git fetch origin "$BRANCH" > /dev/null 2>&1; then
    LOCAL=$(git rev-parse HEAD)
    REMOTE=$(git rev-parse "origin/$BRANCH" 2>/dev/null || echo "$LOCAL")
    if [ "$LOCAL" != "$REMOTE" ]; then
      git pull origin "$BRANCH" --quiet && echo "  ✅ 已更新到 $(git rev-parse --short HEAD)"
    else
      echo "  ✅ 已是最新（$(git rev-parse --short HEAD)）"
    fi
  else
    echo "  ⚠️  无法连接远程，使用本地代码"
  fi
else
  echo "  ⚠️  非 git 仓库，跳过拉取"
fi

# ---- 2. 编译 ----
echo ""
echo "[2/4] 编译..."
if [ "$MODULE" = "all" ]; then
  echo "  全量编译（约 10-12 分钟）..."
  mvn -B -ntp -DskipTests -Dmaven.test.skip=true package > /tmp/build.log 2>&1
else
  echo "  增量编译（约 2-3 分钟）..."
  mvn -B -ntp -DskipTests -Dmaven.test.skip=true -pl "$PL" -am package > /tmp/build.log 2>&1
fi

if [ $? -ne 0 ]; then
  echo ""
  echo "  ❌ 编译失败，错误摘要："
  grep -E "ERROR.*\.java|BUILD FAILURE" /tmp/build.log | head -10
  echo ""
  echo "  完整日志：/tmp/build.log"
  exit 1
fi
echo "  ✅ 编译成功"

# ---- 3. 重启服务 ----
if [ "$MODULE" = "all" ]; then
  echo ""
  echo "[3/4] 全量重启（用 start-services.sh）..."
  bash scripts/start-services.sh all
else
  echo ""
  echo "[3/4] 重启 $MODULE..."
  pkill -f "$(basename "$JAR")" 2>/dev/null
  sleep 5
  pkill -9 -f "$(basename "$JAR")" 2>/dev/null
  sleep 2

  nohup $JAVA_HOME/bin/java \
    -Xms$(( ${HEAP%m} / 2 ))m -Xmx$HEAP \
    -XX:+UseG1GC -XX:MaxGCPauseMillis=200 \
    -XX:MetaspaceSize=96m -XX:MaxMetaspaceSize=192m \
    -Xss512k -XX:MaxDirectMemorySize=128m \
    -XX:+UseStringDeduplication \
    -Dfile.encoding=UTF-8 -Duser.timezone=Asia/Shanghai \
    -jar "$JAR" \
    --spring.profiles.active=local \
    > "logs/$MODULE.out.log" 2>&1 &

  echo "  PID=$!，等待就绪..."
  for i in $(seq 1 120); do
    sleep 1
    if ss -tln 2>/dev/null | grep -q ":$PORT "; then
      echo "  ✅ 就绪（${i}s）"
      break
    fi
    if [ "$i" = "120" ]; then
      echo "  ❌ 超时，错误日志："
      tail -20 "logs/$MODULE.out.log" | grep -E "ERROR|Exception" | head -5
      exit 1
    fi
  done
fi

# ---- 4. 验证 ----
echo ""
echo "[4/4] 验证..."
if [ -n "$PORT" ]; then
  CODE=$(curl -s -o /dev/null -w "%{http_code}" --max-time 5 \
    -X POST "http://127.0.0.1:$PORT/admin-api/system/auth/login" 2>/dev/null)
  echo "  $MODULE (:$PORT) → HTTP $CODE"
fi

# 公网验证
PUB=$(curl -s -o /dev/null -w "%{http_code}" --max-time 5 \
  -X POST "http://127.0.0.1:48080/admin-api/system/auth/login" \
  -H "Content-Type: application/json" -H "tenant-id: 1" \
  -d '{"username":"admin","password":"admin123"}' 2>/dev/null)
echo "  登录链路 → HTTP $PUB"

END_TS=$(date +%s)
echo ""
echo "════════════════════════════════════════════════"
echo "  ✅ 完成，耗时 $((END_TS - START_TS)) 秒"
echo "════════════════════════════════════════════════"
free -m | awk 'NR==2{printf "  内存: 已用 %dMB / 可用 %dMB\n", $3, $7}'
