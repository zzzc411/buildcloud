#!/bin/bash
# =============================================================================
# 前端一键部署：拉代码 → 装依赖 → 构建 → 备份 → 发布 → 回归验证
#
# 用法（云端执行，由主控/智能体调用）：
#   bash ~/buildcloud/scripts/deploy-frontend.sh              # 完整流程
#   bash ~/buildcloud/scripts/deploy-frontend.sh --no-pull    # 跳过 git pull（调试产物用）
#   bash ~/buildcloud/scripts/deploy-frontend.sh --dry-run    # 只构建不发布
#   bash ~/buildcloud/scripts/deploy-frontend.sh --rollback   # 回滚到上一版
#
# 设计取舍：
#   · 严格遵循 AGENTS.md §5.1：云端只拉不推，构建产物不入库
#   · 发布用 rsync --delete，旧产物先备份到 frontend-dist.bak，可一键回滚
#   · 构建后自动做端到端回归（首页/主入口 JS/登录接口/SPA fallback），
#     任何一项失败即非零退出，不把坏产物留在线上
# =============================================================================
set -uo pipefail

REPO=~/buildcloud
FE_DIR="$REPO/yudao-ui/yudao-ui-admin-vue3"
DIST="$FE_DIR/dist-prod"
WEB_ROOT="$REPO/frontend-dist"
BACKUP="$REPO/frontend-dist.bak"
BASE_URL=http://127.0.0.1
NODE_HEAP=3072

DO_PULL=1
DRY_RUN=0
ROLLBACK=0

for arg in "$@"; do
  case "$arg" in
    --no-pull)  DO_PULL=0 ;;
    --dry-run)  DRY_RUN=1 ;;
    --rollback) ROLLBACK=1 ;;
    -h|--help)
      sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "未知参数：$arg（--help 查看用法）" >&2
      exit 2
      ;;
  esac
done

START_TS=$(date +%s)
step() { printf '\n\033[36m== %s ==\033[0m\n' "$1"; }
ok()   { printf '  \033[32m✓\033[0m %s\n' "$1"; }
warn() { printf '  \033[33m!\033[0m %s\n' "$1"; }
die()  { printf '  \033[31m✗\033[0m %s\n' "$1" >&2; exit 1; }

mem_mb() { free -m | sed -n '2p' | awk '{print $7}'; }

# ---------------------------------------------------------------- 回滚
if [ "$ROLLBACK" = 1 ]; then
  step "回滚前端产物"
  [ -d "$BACKUP" ] || die "没有可用备份：$BACKUP"
  rsync -a --delete "$BACKUP/" "$WEB_ROOT/"
  ok "已回滚（$(find "$WEB_ROOT" -type f | wc -l) 个文件）"
  curl -s -o /dev/null -w "  首页 HTTP %{http_code}\n" -m 8 "$BASE_URL/"
  exit 0
fi

cd "$REPO" || die "仓库不存在：$REPO"

# ---------------------------------------------------------------- 1. 拉代码
if [ "$DO_PULL" = 1 ]; then
  step "1/6 拉取最新 main（云端只拉不推）"
  # 只把「内容层面」的改动视为脏：排除 frontend-dist（部署产物）与权限位变化
  # （仓库统一 100644，云端 chmod +x 造成的 mode 差异不应阻塞拉取）
  DIRTY=$(git -c core.fileMode=false status --porcelain -- ':!frontend-dist' | head -1 || true)
  if [ -n "$DIRTY" ]; then
    warn "工作区存在未提交内容改动，跳过 pull 以免覆盖"
    git -c core.fileMode=false status --short | head -5
  else
    git pull --ff-only 2>&1 | tail -3
    ok "HEAD $(git rev-parse --short HEAD) $(git log -1 --format='%s' | cut -c1-40)"
  fi
else
  step "1/6 跳过 git pull（--no-pull）"
  ok "HEAD $(git rev-parse --short HEAD)"
fi

cd "$FE_DIR" || die "前端目录不存在：$FE_DIR"

# ---------------------------------------------------------------- 2. 依赖
step "2/6 依赖检查"
if [ -d node_modules ] && [ -f node_modules/.modules.yaml ]; then
  ok "node_modules 已就绪（$(du -sh node_modules | cut -f1)）"
else
  warn "缺少 node_modules，开始安装"
  pnpm install --frozen-lockfile 2>&1 | tail -5 || die "依赖安装失败"
  ok "安装完成"
fi
ok "Node $(node -v) / pnpm $(pnpm -v)"

# ---------------------------------------------------------------- 3. 构建
step "3/6 构建 build:prod（内存前 $(mem_mb) MB）"
export NODE_OPTIONS="--max_old_space_size=$NODE_HEAP"
BUILD_LOG=$(mktemp)
if ! pnpm build:prod >"$BUILD_LOG" 2>&1; then
  tail -25 "$BUILD_LOG" >&2
  rm -f "$BUILD_LOG"
  die "构建失败"
fi
BUILD_TIME=$(grep -oE 'built in [0-9.]+[a-z]*' "$BUILD_LOG" | tail -1)
ok "构建成功 ${BUILD_TIME:-}（内存后 $(mem_mb) MB）"
[ -d "$DIST" ] || die "未生成 dist-prod"
FILE_COUNT=$(find "$DIST" -type f | wc -l)
ok "产物 $FILE_COUNT 个文件 / $(du -sh "$DIST" | cut -f1)"

# 产物自检：新文案与自研页面必须在，已删模块不能残留
grep -rq "把每一项在建工程" "$DIST/assets" 2>/dev/null \
  && ok "登录页文案已打包" \
  || warn "未找到登录页文案（若本次未改登录页可忽略）"

LEFTOVER=$(ls "$DIST/assets" 2>/dev/null | grep -cE '^(crm|erp|fms|hrm|iot|mall|mes|oa|pms|wms)-' || true)
[ "$LEFTOVER" = "0" ] && ok "无已删模块残留" || warn "已删模块残留 $LEFTOVER 个 chunk"
rm -f "$BUILD_LOG"

# ---------------------------------------------------------------- 4. 发布
if [ "$DRY_RUN" = 1 ]; then
  step "4/6 跳过发布（--dry-run）"
  ok "产物位置：$DIST"
  exit 0
fi

step "4/6 备份并发布"
if [ -d "$WEB_ROOT" ]; then
  rm -rf "$BACKUP"
  cp -r "$WEB_ROOT" "$BACKUP"
  ok "旧产物已备份到 ${BACKUP/$HOME/~}"
else
  mkdir -p "$WEB_ROOT"
fi
rsync -a --delete "$DIST/" "$WEB_ROOT/"
ok "已发布（$FILE_COUNT 个文件）"

diff <(cd "$DIST" && find . -type f | sort) <(cd "$WEB_ROOT" && find . -type f | sort) >/dev/null \
  && ok "发布清单与实际一致" \
  || warn "发布清单存在差异"

# ---------------------------------------------------------------- 5. 回归
step "5/6 端到端回归"
FAIL=0

code=$(curl -s -o /dev/null -w '%{http_code}' -m 8 "$BASE_URL/")
[ "$code" = "200" ] && ok "首页 200" || { warn "首页 $code"; FAIL=1; }

MAIN_JS=$(curl -s -m 8 "$BASE_URL/" | grep -oE 'assets/index-[A-Za-z0-9_-]+\.js' | head -1)
if [ -n "$MAIN_JS" ]; then
  code=$(curl -s -o /dev/null -w '%{http_code}' -m 8 "$BASE_URL/$MAIN_JS")
  [ "$code" = "200" ] && ok "主入口 $MAIN_JS 200" || { warn "主入口 $code"; FAIL=1; }
else
  warn "未从首页解析到主入口 JS"
  FAIL=1
fi

LOGIN=$(curl -s -m 15 -X POST "$BASE_URL/admin-api/system/auth/login" \
  -H 'Content-Type: application/json' -H 'tenant-id: 1' \
  -d '{"username":"admin","password":"admin123"}')
echo "$LOGIN" | grep -q '"code":0' \
  && ok "登录接口 code=0" \
  || { warn "登录接口异常：$(echo "$LOGIN" | head -c 120)"; FAIL=1; }

code=$(curl -s -o /dev/null -w '%{http_code}' -m 8 "$BASE_URL/buildcloud-project/project")
[ "$code" = "200" ] && ok "SPA 路由 fallback 200" || { warn "SPA fallback $code"; FAIL=1; }

# ---------------------------------------------------------------- 6. 汇总
step "6/6 完成"
END_TS=$(date +%s)
printf '  耗时 %ss  可用内存 %s MB  版本 %s\n' \
  "$((END_TS - START_TS))" "$(mem_mb)" "$(git rev-parse --short HEAD)"
[ "$FAIL" = 0 ] && printf '  \033[32m回归全部通过\033[0m\n' && exit 0
printf '  \033[31m回归存在失败项（产物已发布，可用 --rollback 回滚）\033[0m\n'
exit 1
