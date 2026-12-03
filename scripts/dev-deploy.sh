#!/bin/bash
# =============================================================================
# 后端构建与重启（AGENTS.md §5.2 唯一入口）
#
# 用途：一条命令完成「拉代码 → 增量编译 → 备份旧 jar → 重启 → 探活验证」
#
# 用法（在本地 DSH 执行）：
#   ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/dev-deploy.sh material"
#   ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/dev-deploy.sh all"      # 改了 pom.xml / 新增模块
#   ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/dev-deploy.sh project --rollback"  # 回到上一个 jar
#
# 设计取舍：
#   · 增量编译（-pl <module> -am）而不是全量，2-3 分钟 vs 10-12 分钟
#   · 不改服务器上的源码：仅当工作区**干净**时才编译，脏了就中止（AGENTS §5.1 铁律 1/4）
#   · 重启前把现网 jar 备份成 <jar>.prev，失败可用 --rollback 秒级还原
#   · 验证看响应体 code 而不是只看 HTTP 200（基座契约下 HTTP 200 + code=401 是常见假绿）
#   · 服务清单（模块路径/端口/堆）统一读 scripts/services.conf，禁止在此重复维护
# =============================================================================
set -u

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR/.." || exit 1
BASE=$(pwd)

# shellcheck disable=SC1091
. "$SCRIPT_DIR/services.conf"

usage() {
  echo "用法：$0 <gateway|system|infra|bpm|project|material|report|ai|all> [--rollback] [--no-pull]"
  echo "  --rollback  用上一次部署备份的 jar 重启目标服务（不编译）"
  echo "  --no-pull   跳过 git pull（仅用于离线/紧急场景，正常不要用）"
  exit 1
}

MODULE=""
MODE=deploy
NO_PULL=0
for arg in "$@"; do
  case "$arg" in
    --rollback) MODE=rollback ;;
    --no-pull)  NO_PULL=1 ;;
    -h|--help)  usage ;;
    -*)         echo "❌ 未知参数：$arg"; usage ;;
    *)
      if [ -n "$MODULE" ]; then echo "❌ 只接受一个模块名"; usage; fi
      MODULE="$arg"
      ;;
  esac
done
[ -z "$MODULE" ] && usage

if ! service_is_all "$MODULE"; then
  FOUND=0
  for row in "${SERVICES[@]}"; do
    svc=$(echo "$row" | cut -d'|' -f1 | xargs)
    [ "$svc" = "$MODULE" ] && FOUND=1
  done
  if [ "$FOUND" -eq 0 ]; then
    echo "❌ 未知模块：$MODULE（见 scripts/services.conf）"
    usage
  fi
fi

# ---- 解析模块参数 ----
if service_is_all "$MODULE"; then
  # 全量模式：编译全部，然后交给 start-services.sh 按依赖顺序全量重启
  PL=""
  JAR=""
  PORT=""
  HEAP=""
else
  PL=""
  JAR=""
  PORT=""
  HEAP=""
  for row in "${SERVICES[@]}"; do
    IFS='|' read -r _svc _pl _port _heap _path _how <<< "$row"
    _svc=$(echo "$_svc" | xargs); _pl=$(echo "$_pl" | xargs)
    if [ "$_svc" = "$MODULE" ]; then
      PL="$_pl"
      JAR=$(service_jar "$_svc" "$_pl")
      PORT=$(echo "$_port" | xargs)
      HEAP=$(echo "$_heap" | xargs)
      break
    fi
  done
fi

# ---- 停止 / 启动：与 start-services.sh 共用同一套 JVM 参数 ----
stop_service() {
  local jar_base
  jar_base=$(basename "$1")
  PGIDS=$(pgrep -f "$jar_base" 2>/dev/null || true)
  if [ -z "$PGIDS" ]; then
    echo "  （$jar_base 未在运行）"
    return 0
  fi
  # shellcheck disable=SC2086
  kill $PGIDS 2>/dev/null || true
  for _ in $(seq 1 15); do
    sleep 1
    # pgrep 不在时（非 Linux 环境）直接视为已退出，避免死等
    command -v pgrep > /dev/null 2>&1 || return 0
    pgrep -f "$jar_base" > /dev/null 2>&1 || return 0
  done
  echo "  ⚠️  15 秒内未正常退出，强制 kill -9"
  pkill -9 -f "$jar_base" 2>/dev/null || true
  sleep 2
}

start_service() {
  bash "$SCRIPT_DIR/start-services.sh" "$1"
}

START_TS=$(date +%s)

if [ "$MODE" = "rollback" ]; then
  if service_is_all "$MODULE"; then
    echo "❌ --rollback 只支持单个服务；全量回滚请逐个执行"
    exit 1
  fi
  if [ ! -f "$JAR.prev" ]; then
    echo "❌ 没有可回滚的备份：$JAR.prev（该服务尚未通过本脚本部署过）"
    exit 1
  fi
  echo "════════════════════════════════════════════════"
  echo "  回滚 $MODULE → 上一个 jar    $(date '+%H:%M:%S')"
  echo "════════════════════════════════════════════════"
  cp -f "$JAR.prev" "$JAR"
  stop_service "$JAR"
  if ! start_service "$MODULE"; then
    echo "❌ 回滚后服务未能就绪，请立即人工介入：tail -50 logs/${MODULE}.out.log"
    exit 1
  fi
  echo ""
  echo "⚠️  回滚只还原产物。服务器源码仍是 main 最新版，"
  echo "   下次正常部署会再次编译当前源码——如需彻底回退，先在本地 git revert 再部署。"
  exit 0
fi

echo "════════════════════════════════════════════════"
echo "  后端部署：$MODULE    $(date '+%H:%M:%S')"
echo "════════════════════════════════════════════════"

# ------------------------------------------------------------------ 1. 拉代码
echo ""
echo "[1/5] 拉取代码..."
if git rev-parse --git-dir > /dev/null 2>&1; then
  BRANCH=$(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo main)
  DIRTY=$(git -c core.fileMode=false status --porcelain -- ':!frontend-dist' -- ':!logs' ':!*.prev' | head -1)
  if [ -n "$DIRTY" ] && [ "$NO_PULL" -eq 0 ]; then
    echo "  ❌ 云端工作区有未提交的内容改动，已中止（禁止在云端直接改源码，AGENTS §5.1 铁律 1/4）："
    git -c core.fileMode=false status --short -- ':!frontend-dist' -- ':!logs' ':!*.prev' | head -10 | sed 's/^/     /'
    echo ""
    echo "  处理方式（选一个）："
    echo "    ① 改动应保留 → 回流到本地提交推送，然后在云端 git checkout -- <文件> 丢弃"
    echo "    ② 改动是垃圾 → 在云端 git checkout -- <文件> 后重跑本脚本"
    echo "    ③ 确实要跳过拉取、用当前工作区编译 → 显式加 --no-pull（会在上面留痕）"
    exit 1
  fi
  if [ "$NO_PULL" -eq 1 ]; then
    echo "  ⚠️  --no-pull：跳过 git pull，使用当前工作区 HEAD $(git rev-parse --short HEAD)"
    [ -n "$DIRTY" ] && echo "     注意：工作区脏且未拉取，线上版本可能不等于 origin/$BRANCH"
  elif timeout 25 git fetch origin "$BRANCH" > /dev/null 2>&1; then
    LOCAL=$(git rev-parse HEAD)
    REMOTE=$(git rev-parse "origin/$BRANCH" 2>/dev/null || echo "$LOCAL")
    if [ "$LOCAL" != "$REMOTE" ]; then
      git pull origin "$BRANCH" --quiet && echo "  ✅ 已更新到 $(git rev-parse --short HEAD)"
    else
      echo "  ✅ 已是最新（$(git rev-parse --short HEAD)）"
    fi
  else
    echo "  ⚠️  无法连接远程，使用本地代码 $(git rev-parse --short HEAD)"
  fi
else
  echo "  ⚠️  非 git 仓库，跳过拉取"
fi

# ------------------------------------------------------------------ 2. 编译
echo ""
echo "[2/5] 编译..."
if service_is_all "$MODULE"; then
  echo "  全量编译（约 10-12 分钟，pom.xml 改动或新模块时使用）..."
  mvn -B -ntp -DskipTests -Dmaven.test.skip=true package > /tmp/dev-deploy-build.log 2>&1
else
  echo "  增量编译 $PL（约 2-3 分钟）..."
  mvn -B -ntp -DskipTests -Dmaven.test.skip=true -pl "$PL" -am package > /tmp/dev-deploy-build.log 2>&1
fi

if [ $? -ne 0 ]; then
  echo ""
  echo "  ❌ 编译失败，错误摘要："
  grep -E "ERROR.*\.java|BUILD FAILURE" /tmp/dev-deploy-build.log | head -10
  echo ""
  echo "  完整日志：/tmp/dev-deploy-build.log"
  echo "  线上服务未受影响（尚未重启）。"
  exit 1
fi
echo "  ✅ 编译成功"

# ------------------------------------------------------------------ 3. 备份旧 jar
echo ""
echo "[3/5] 备份现有 jar..."
if service_is_all "$MODULE"; then
  for row in "${SERVICES[@]}"; do
    IFS='|' read -r _svc _pl _port _heap _path _how <<< "$row"
    _svc=$(echo "$_svc" | xargs); _pl=$(echo "$_pl" | xargs)
    _jar=$(service_jar "$_svc" "$_pl")
    [ -f "$_jar" ] && cp -f "$_jar" "$_jar.prev" && echo "  $_svc → $(basename "$_jar").prev"
  done
else
  if [ -f "$JAR" ]; then
    cp -f "$JAR" "$JAR.prev"
    echo "  $MODULE → $(basename "$JAR").prev"
  else
    echo "  （首次部署，无需备份）"
  fi
fi

# ------------------------------------------------------------------ 4. 重启
echo ""
echo "[4/5] 重启..."
if service_is_all "$MODULE"; then
  # start-services.sh all 会按 system → gateway → 自研 的顺序串行启动并自检
  bash "$SCRIPT_DIR/start-services.sh" --restart
else
  stop_service "$JAR"
  if ! start_service "$MODULE"; then
    echo ""
    echo "  ❌ 服务未能就绪。日志：tail -50 logs/${MODULE}.out.log"
    echo "     如需回滚：bash $0 ${MODULE} --rollback"
    exit 1
  fi
fi

START_END=$(date +%s)
echo "  重启耗时 $((START_END - START_TS)) 秒（含编译）"

# ------------------------------------------------------------------ 5. 验证
echo ""
echo "[5/5] 验证（看响应体 code，不只看 HTTP 200）..."
set +e
bash "$SCRIPT_DIR/check-health.sh" "$MODULE"
HEALTH_RC=$?
set -e

END_TS=$(date +%s)
echo ""
echo "════════════════════════════════════════════════"
if [ "$HEALTH_RC" -eq 0 ]; then
  echo "  ✅ 部署成功  耗时 $((END_TS - START_TS)) 秒  版本 $(git rev-parse --short HEAD 2>/dev/null || echo 'n/a')"
else
  echo "  ❌ 探活未通过  耗时 $((END_TS - START_TS)) 秒"
  echo "     先看日志：tail -50 logs/${MODULE}.out.log"
  echo "     如需回滚：bash $0 ${MODULE} --rollback"
fi
echo "════════════════════════════════════════════════"
free -m | awk 'NR==2{printf "  内存: 已用 %dMB / 可用 %dMB\n", $3, $7}'

exit $HEALTH_RC
