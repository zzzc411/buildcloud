#!/bin/bash
# =============================================================================
# 前端构建与发布（AGENTS.md §5.1 强制流程）
#
# 用途：一条命令完成「拉代码 → 依赖检查 → 构建 → 产物自检 → 备份 → 发布 → 回归」
#
# 为什么必须是脚本而不是手工命令：
#   手工执行容易漏掉「备份」和「回归」两步，把坏产物直接留在线上。
#   本脚本任何一步失败都立即中止，不发布半成品。
#
# 用法：
#   bash ~/buildcloud/scripts/deploy-frontend.sh            # 正常发布
#   bash ~/buildcloud/scripts/deploy-frontend.sh --rollback # 回滚到上一版
#   bash ~/buildcloud/scripts/deploy-frontend.sh --skip-build  # 只发布已有产物
# =============================================================================
set -u

cd ~/buildcloud 2>/dev/null || { echo "❌ ~/buildcloud 不存在"; exit 1; }
BASE=$(pwd)
UI_DIR="$BASE/yudao-ui/yudao-ui-admin-vue3"
DIST_DIR="$BASE/frontend-dist"
BACKUP_DIR="$BASE/frontend-dist.bak"
LOG="$BASE/logs/frontend-build.log"

mkdir -p "$BASE/logs"

MODE="${1:-build}"

# ------------------------------------------------------------------ 回滚
if [ "$MODE" = "--rollback" ]; then
  if [ ! -d "$BACKUP_DIR" ]; then
    echo "❌ 没有备份可回滚：$BACKUP_DIR"
    exit 1
  fi
  echo "[回滚] 用备份替换当前产物..."
  rm -rf "$DIST_DIR"
  mv "$BACKUP_DIR" "$DIST_DIR"
  chmod -R 755 "$DIST_DIR"
  echo "✅ 已回滚"
  exit 0
fi

START=$(date +%s)
echo "════════════════════════════════════════════════"
echo "  前端发布  $(date '+%Y-%m-%d %H:%M:%S')"
echo "════════════════════════════════════════════════"

# ------------------------------------------------------------------ 1. 拉代码
echo ""
echo "[1/6] 拉取代码..."
if git rev-parse --git-dir > /dev/null 2>&1; then
  BRANCH=$(git rev-parse --abbrev-ref HEAD)
  # 脏工作区保护：内容有未提交改动时不 pull，避免覆盖他人正在调试的改动。
  # 用 core.fileMode=false 忽略权限位差异（chmod +x 不应触发此保护）。
  DIRTY=$(git -c core.fileMode=false status --porcelain -- ':!frontend-dist' -- ':!logs' | head -1)
  if [ -n "$DIRTY" ]; then
    echo "  ⚠️  工作区有未提交改动，跳过 pull（构建将使用当前工作区代码）"
    git -c core.fileMode=false status --short -- ':!frontend-dist' -- ':!logs' | head -5 | sed 's/^/     /'
  elif timeout 25 git fetch origin "$BRANCH" > /dev/null 2>&1; then
    LOCAL=$(git rev-parse HEAD)
    REMOTE=$(git rev-parse "origin/$BRANCH" 2>/dev/null || echo "$LOCAL")
    if [ "$LOCAL" != "$REMOTE" ]; then
      git pull origin "$BRANCH" --quiet && echo "  已更新到 $(git rev-parse --short HEAD)"
    else
      echo "  已是最新（$(git rev-parse --short HEAD)）"
    fi
  else
    echo "  ⚠️  无法连接远程，使用本地代码"
  fi
fi

# 检查前端源码是否完整（防止只有产物没有源码）
if [ ! -d "$UI_DIR/src" ]; then
  echo "❌ 前端源码缺失：$UI_DIR/src"
  exit 1
fi
if [ ! -f "$UI_DIR/package.json" ]; then
  echo "❌ package.json 缺失"
  exit 1
fi
# build/ 目录是 vite 配置依赖，曾被 .gitignore 裸 build/ 规则误伤
if [ ! -d "$UI_DIR/build/vite" ]; then
  echo "❌ build/vite 缺失（.gitignore 可能误伤了 build/ 目录）"
  echo "   修复：git check-ignore -v yudao-ui/yudao-ui-admin-vue3/build/vite/index.ts"
  exit 1
fi
echo "  ✅ 源码完整"

# ------------------------------------------------------------------ 2. 依赖检查
echo ""
echo "[2/6] 检查依赖..."
if ! command -v pnpm > /dev/null 2>&1; then
  echo "  ❌ pnpm 未安装"
  exit 1
fi
echo "  pnpm $(pnpm --version)"

if [ ! -d "$UI_DIR/node_modules" ]; then
  echo "  node_modules 不存在，安装中（首次约 6 分钟）..."
  (cd "$UI_DIR" && pnpm install --ignore-scripts > "$LOG.install" 2>&1)
  if [ $? -ne 0 ]; then
    echo "  ❌ 依赖安装失败，日志：$LOG.install"
    exit 1
  fi
fi
echo "  ✅ 依赖就绪"

# ------------------------------------------------------------------ 3. 构建
if [ "$MODE" = "--skip-build" ]; then
  echo ""
  echo "[3/6] 跳过构建（--skip-build）"
else
  echo ""
  echo "[3/6] 构建中（约 40-90 秒）..."
  (cd "$UI_DIR" && VITE_CONFIG_NATIVE_IGNORE_WARNING=true \
    pnpm build:prod > "$LOG" 2>&1)
  if [ $? -ne 0 ]; then
    echo "  ❌ 构建失败，错误摘要："
    grep -E "error|ERROR|Error" "$LOG" | head -10
    echo ""
    echo "  完整日志：$LOG"
    exit 1
  fi
  echo "  ✅ 构建成功"
fi

# ------------------------------------------------------------------ 4. 产物自检
echo ""
echo "[4/6] 产物自检..."
BUILT_DIR=""
for d in "$UI_DIR/dist-prod" "$UI_DIR/dist"; do
  [ -d "$d" ] && { BUILT_DIR="$d"; break; }
done
if [ -z "$BUILT_DIR" ]; then
  echo "  ❌ 未找到构建产物（dist-prod 或 dist）"
  exit 1
fi

FILE_COUNT=$(find "$BUILT_DIR" -type f | wc -l)
if [ "$FILE_COUNT" -lt 50 ]; then
  echo "  ❌ 产物文件数异常：$FILE_COUNT（应 > 50）"
  exit 1
fi
if [ ! -f "$BUILT_DIR/index.html" ]; then
  echo "  ❌ 产物缺少 index.html"
  exit 1
fi
# 关键入口 JS 必须存在（防止构建静默产出空壳）
JS_COUNT=$(find "$BUILT_DIR" -name "*.js" | wc -l)
if [ "$JS_COUNT" -lt 10 ]; then
  echo "  ❌ JS 文件数异常：$JS_COUNT"
  exit 1
fi
# 品牌检查：确认是新构建而不是旧产物
if grep -q "芋道" "$BUILT_DIR/index.html" 2>/dev/null; then
  echo "  ⚠️  产物 index.html 仍含旧品牌（芋道）"
fi
echo "  ✅ $FILE_COUNT 个文件 / $JS_COUNT 个 JS"

# ------------------------------------------------------------------ 5. 备份并发布
echo ""
echo "[5/6] 备份并发布..."
if [ -d "$DIST_DIR" ]; then
  rm -rf "$BACKUP_DIR"
  cp -r "$DIST_DIR" "$BACKUP_DIR"
  echo "  已备份上一版到 $(basename "$BACKUP_DIR")"
fi
rm -rf "$DIST_DIR"
cp -r "$BUILT_DIR" "$DIST_DIR"
chmod -R 755 "$DIST_DIR"
chmod 755 /home/ubuntu 2>/dev/null
echo "  ✅ 已发布到 $(basename "$DIST_DIR")"

# ------------------------------------------------------------------ 6. 回归
echo ""
echo "[6/6] 端到端回归..."
sleep 1

PASS=0
FAIL=0
check() {
  local name=$1 url=$2 method=${3:-GET} expect=${4:-200}
  local code
  if [ "$method" = "POST" ]; then
    code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 8 -X POST "$url" \
      -H "Content-Type: application/json" -H "tenant-id: 1" \
      -d '{"username":"admin","password":"admin123"}' 2>/dev/null)
  else
    code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 8 "$url" 2>/dev/null)
  fi
  if [ "$code" = "$expect" ]; then
    echo "  ✅ $name → HTTP $code"
    PASS=$((PASS + 1))
  else
    echo "  ❌ $name → HTTP $code（期望 $expect）"
    FAIL=$((FAIL + 1))
  fi
}

check "首页" "http://127.0.0.1/"
check "图标" "http://127.0.0.1/logo-buildcloud.svg"
check "登录接口" "http://127.0.0.1/admin-api/system/auth/login" POST
check "SPA fallback" "http://127.0.0.1/system/user"

# 主入口 JS 可访问性
MAIN_JS=$(grep -oE 'assets/index-[A-Za-z0-9_-]+\.js' "$DIST_DIR/index.html" 2>/dev/null | head -1)
if [ -n "$MAIN_JS" ]; then
  check "主入口 JS" "http://127.0.0.1/$MAIN_JS"
else
  echo "  ⚠️  index.html 中未找到主入口 JS 引用"
fi

END=$(date +%s)
echo ""
echo "════════════════════════════════════════════════"
if [ $FAIL -eq 0 ]; then
  echo "  ✅ 发布成功  耗时 $((END - START)) 秒  回归 $PASS/$((PASS + FAIL))"
  echo ""
  # 访问地址来源优先级：环境变量 > deploy.conf > 外网探测 > 内网 IP 兜底
  # 云服务器上 hostname -I 返回内网 IP，用户访问不到，必须优先取公网
  PUB_IP="${BUILDCLOUD_PUBLIC_HOST:-}"

  read_conf_host() {
    [ -f "$BASE/deploy.conf" ] || return 0
    sed -n 's/^[[:space:]]*PUBLIC_HOST[[:space:]]*=[[:space:]]*//p' "$BASE/deploy.conf" \
      | tail -1 | sed 's/[[:space:]"'\'']//g'
  }

  if [ -z "$PUB_IP" ]; then
    PUB_IP=$(read_conf_host)
  fi
  if [ -z "$PUB_IP" ]; then
    PUB_IP=$(curl -s --max-time 3 https://api.ipify.org 2>/dev/null || true)
  fi
  [ -z "$PUB_IP" ] && PUB_IP=$(hostname -I | awk '{print $1}')
  echo "  访问地址：http://${PUB_IP}/"
  echo "  产物文件：$FILE_COUNT 个"
  echo "────────────────────────────────────────────────"
  echo "  回滚命令：bash $0 --rollback"
else
  echo "  ❌ 回归失败 $FAIL 项  建议立即回滚："
  echo "     bash $0 --rollback"
fi
echo "════════════════════════════════════════════════"

exit $([ $FAIL -eq 0 ] && echo 0 || echo 1)
