#!/bin/bash
# =============================================================================
# 导入示例知识库（W8-P11）
#
# 用途：给 RAG 演示准备数据。向量库为空时前端问答页没有内容可搜。
#
# 数据来源：
#   1. generated-tables.pdf —— 带表格的建筑材料验收规范（MinerU 可正确解析）
#   2. GB50204-2015.pdf    —— 真实国标（字体损坏，用于演示质量降级）
#
# 为什么用 curl 上传而不是直接写数据库：
#   走真实的 /doc/upload 接口 → 触发完整的「解析 → 分块 → 向量化 → 入库」链路，
#   这既是导入数据，也是一次端到端验证。直接 INSERT 只能验证表结构，验证不了链路。
#
# 用法：bash scripts/seed-ai-knowledge.sh
# =============================================================================
set -u

HOST="${HOST:-127.0.0.1}"
BASE="http://$HOST/admin-api"
TENANT=1

echo "════════════════════════════════════════════════"
echo "  导入示例知识库  $(date '+%H:%M:%S')"
echo "════════════════════════════════════════════════"

# ---- 登录拿 token ----
echo ""
echo "[1/3] 登录..."
LOGIN=$(curl -s -X POST "$BASE/system/auth/login" \
  -H "Content-Type: application/json" -H "tenant-id: $TENANT" \
  -d '{"username":"admin","password":"admin123"}')
TOKEN=$(echo "$LOGIN" | grep -oE '"accessToken":"[^"]+"' | cut -d'"' -f4)
if [ -z "$TOKEN" ]; then
  echo "  ❌ 登录失败：$LOGIN"
  exit 1
fi
echo "  ✅ 已登录"

# ---- 检查 ai 服务 ----
echo ""
echo "[2/3] 检查 AI 服务..."
HEALTH=$(curl -s "$BASE/buildcloud-ai/health" -H "tenant-id: $TENANT")
if ! echo "$HEALTH" | grep -q '"code":0'; then
  echo "  ❌ AI 服务未就绪：$HEALTH"
  echo "  先执行：bash scripts/dev-deploy.sh ai"
  exit 1
fi
echo "  ✅ AI 服务健康"

# ---- 上传文档 ----
echo ""
echo "[3/3] 上传文档..."

upload() {
  local file=$1 name=$2
  if [ ! -f "$file" ]; then
    echo "  ⚠️  文件不存在：$file"
    return 1
  fi

  local resp
  resp=$(curl -s -X POST "$BASE/buildcloud-ai/doc/upload" \
    -H "Authorization: Bearer $TOKEN" -H "tenant-id: $TENANT" \
    -F "file=@$file;filename=$name" --max-time 300)

  local code chunk status
  code=$(echo "$resp" | grep -oE '"code":[0-9]+' | cut -d: -f2)
  chunk=$(echo "$resp" | grep -oE '"chunkCount":[0-9]+' | cut -d: -f2)
  status=$(echo "$resp" | grep -oE '"status":[0-9]+' | cut -d: -f2)

  if [ "$code" = "0" ]; then
    if [ "${status:-0}" = "1" ]; then
      echo "  ✅ $name → ${chunk:-0} chunks"
    else
      echo "  ⚠️  $name → 已入库但向量化失败（status=$status）"
      echo "     原因：$(echo "$resp" | grep -oE '"failReason":"[^"]*"' | cut -d'"' -f4 | head -c 150)"
    fi
  else
    echo "  ❌ $name 上传失败：$(echo "$resp" | head -c 200)"
  fi
}

# 优先用带表格的 PDF（MinerU 能正确解析，演示效果好）
upload "$PWD/data/sample-docs/generated-tables.pdf" "筑云项目材料验收规范.pdf"
sleep 2
upload "$PWD/data/sample-docs/GB50204-2015.pdf" "混凝土结构工程施工质量验收规范.pdf"

# ---- 汇总 ----
echo ""
echo "───── 当前知识库 ─────"
curl -s "$BASE/buildcloud-ai/doc/page?pageNo=1&pageSize=20" \
  -H "Authorization: Bearer $TOKEN" -H "tenant-id: $TENANT" \
  | grep -oE '"name":"[^"]*"|"chunkCount":[0-9]+|"status":[0-9]+' \
  | paste - - - 2>/dev/null | head -10

echo ""
echo "向量库统计："
source "$PWD/docker/.env" 2>/dev/null
docker exec -e PGPASSWORD="$POSTGRES_PASSWORD" bc-postgres \
  psql -U buildcloud -d buildcloud_ai -t -c \
  "SELECT CONCAT('  chunk 总数: ', COUNT(*)) FROM bc_ai_chunk;" 2>/dev/null | head -1

echo ""
echo "════════════════════════════════════════════════"
echo "  ✅ 导入完成"
echo "  下一步：浏览器打开 → AI 助手 → 知识库问答"
echo "════════════════════════════════════════════════"
