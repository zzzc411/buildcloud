#!/bin/bash
# =============================================================================
# 扩充知识库（W8-P13）
#
# 目的：原来的知识库只有 1 份文档 2 个 chunk，评测区分度太低。
#       本脚本导入一批真实建筑规范文档，把知识库扩到可做严肃评测的规模。
#
# 数据来源：
#   1. 混凝土试块留置规范汇总.md       —— 各施工阶段试块留置规定（多规范汇总）
#   2. 混凝土试件留置养护管理规定.md    —— 苏州市质监站 2023 年文件
#   3. 建筑材料进场验收复检规定.md      —— 水泥/钢筋/砂石等复检批量
#   4. 建筑工程项目管理与质量控制要点.md —— 验收层次/隐蔽工程/安全管理
#   5. GB50204-2015.pdf                —— 真实国标（字体损坏，验证 MinerU 降级能力）
#
# 用法：bash scripts/seed-ai-knowledge-v2.sh
# =============================================================================
set -u

HOST="${HOST:-127.0.0.1}"
BASE="http://$HOST/admin-api"
TENANT=1
DOC_DIR="$PWD/data/sample-docs"

echo "════════════════════════════════════════════════"
echo "  扩充知识库  $(date '+%Y-%m-%d %H:%M:%S')"
echo "════════════════════════════════════════════════"

# ---- 登录 ----
echo ""
echo "[1/3] 登录..."
LOGIN=$(curl -s -X POST "$BASE/system/auth/login" \
  -H "Content-Type: application/json" -H "tenant-id: $TENANT" \
  -d '{"username":"admin","password":"admin123"}')
TOKEN=$(echo "$LOGIN" | grep -oE '"accessToken":"[^"]+"' | cut -d'"' -f4)
if [ -z "$TOKEN" ]; then
  echo "  ❌ 登录失败"
  exit 1
fi
echo "  ✅ 已登录"

# ---- AI 服务 ----
echo ""
echo "[2/3] 检查 AI 服务..."
if ! curl -s "$BASE/buildcloud-ai/health" -H "tenant-id: $TENANT" | grep -q '"code":0'; then
  echo "  ❌ AI 服务未就绪"
  exit 1
fi
echo "  ✅ AI 服务健康"

# ---- 上传 ----
echo ""
echo "[3/3] 上传文档..."

upload() {
  local file=$1
  local name=$(basename "$file")

  if [ ! -f "$file" ]; then
    echo "  ⚠️  文件不存在：$name"
    return 1
  fi

  local resp code chunk status
  resp=$(curl -s -X POST "$BASE/buildcloud-ai/doc/upload" \
    -H "Authorization: Bearer $TOKEN" -H "tenant-id: $TENANT" \
    -F "file=@$file;filename=$name" --max-time 600)

  code=$(echo "$resp" | grep -oE '"code":[0-9]+' | cut -d: -f2)
  chunk=$(echo "$resp" | grep -oE '"chunkCount":[0-9]+' | cut -d: -f2)
  status=$(echo "$resp" | grep -oE '"status":[0-9]+' | cut -d: -f2)

  if [ "$code" = "0" ] && [ "${status:-0}" = "1" ]; then
    echo "  ✅ $name → ${chunk:-0} chunks"
  elif [ "$code" = "0" ]; then
    echo "  ⚠️  $name → 入库但向量化异常 status=$status"
    echo "     $(echo "$resp" | grep -oE '"failReason":"[^"]*"' | cut -d'"' -f4 | head -c 120)"
  else
    echo "  ❌ $name → $resp" | head -c 200
  fi
  sleep 1
}

# 先传结构化 Markdown（解析质量最好）
for f in \
  "混凝土试块留置规范汇总.md" \
  "混凝土试件留置养护管理规定.md" \
  "建筑材料进场验收复检规定.md" \
  "建筑工程项目管理与质量控制要点.md"
do
  upload "$DOC_DIR/$f"
done

# 再传 PDF（验证 PDF 解析链路）
upload "$DOC_DIR/GB50204-2015.pdf"

# ---- 汇总 ----
echo ""
echo "───── 知识库现状 ─────"
curl -s "$BASE/buildcloud-ai/doc/page?pageNo=1&pageSize=20" \
  -H "Authorization: Bearer $TOKEN" -H "tenant-id: $TENANT" \
  | grep -oE '"name":"[^"]*"|"chunkCount":[0-9]+' \
  | paste - - 2>/dev/null | sed 's/^/  /'

echo ""
source "$PWD/docker/.env" 2>/dev/null
echo "向量库统计："
docker exec -e PGPASSWORD="$POSTGRES_PASSWORD" bc-postgres \
  psql -U buildcloud -d buildcloud_ai -t -c \
  "SELECT CONCAT('  chunk 总数: ', COUNT(*)) FROM bc_ai_chunk;" 2>/dev/null | head -1

echo ""
echo "════════════════════════════════════════════════"
echo "  ✅ 扩充完成"
echo "════════════════════════════════════════════════"
