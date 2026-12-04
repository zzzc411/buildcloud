#!/bin/bash
# =============================================================================
# 部署三条自研 BPMN 流程定义（在本地/任意能访问网关的机器上执行）
#
# 作用：把 sql/buildcloud/bpm/*.bpmn20.xml 部署为 bpm-server 的流程定义。
#       等价于仓库里三个 bpm-deploy-*.ps1（PowerShell 版），
#       这里提供 bash 版，便于在 Linux / 云端直接执行。
#
# 用法：
#   GATEWAY=http://127.0.0.1:48080 ADMIN_PASSWORD='<admin口令>' bash scripts/bpm-deploy-all.sh
#
# 前置：
#   - bpm-server 与 system-server 已启动
#   - 已执行 sql/buildcloud/05-bpm-seed.sql（流程分类 PROJECT/FINANCE/MATERIAL、
#     用户组 9201/9202/9203 必须存在，否则创建模型会报分类不存在）
#
# 幂等性：重复执行会产生「新版本」的流程定义并把旧版本挂起，
#         这是 Flowable 的版本管理语义，不是脏数据。
# =============================================================================
set -uo pipefail

GATEWAY="${GATEWAY:-http://127.0.0.1:48080}"
TENANT="${TENANT_ID:-1}"
ADMIN_USER="${ADMIN_USER:-admin}"
ADMIN_PASSWORD="${ADMIN_PASSWORD:-}"
REPO="${REPO:-$HOME/buildcloud}"
BPMN_DIR="${BPMN_DIR:-$REPO/sql/buildcloud/bpm}"

[ -z "$ADMIN_PASSWORD" ] && { echo "❌ 请设置环境变量 ADMIN_PASSWORD（仓库内不落口令，R-1）" >&2; exit 1; }
[ -d "$BPMN_DIR" ] || { echo "❌ BPMN 目录不存在：$BPMN_DIR" >&2; exit 1; }

step() { printf '\n\033[36m== %s ==\033[0m\n' "$1"; }
ok()   { printf '  \033[32m✓\033[0m %s\n' "$1"; }
die()  { printf '  \033[31m✗\033[0m %s\n' "$1" >&2; exit 1; }

# ---------------------------------------------------------------- 登录
step "登录网关"
LOGIN=$(curl -s -m 15 -X POST "$GATEWAY/admin-api/system/auth/login" \
  -H "Content-Type: application/json" -H "tenant-id: $TENANT" \
  -d "{\"username\":\"$ADMIN_USER\",\"password\":\"$ADMIN_PASSWORD\"}")
TOKEN=$(echo "$LOGIN" | grep -o '"accessToken":"[^"]*' | cut -d'"' -f4)
[ -z "$TOKEN" ] && die "登录失败：$(echo "$LOGIN" | head -c 200)"
ok "token=${TOKEN:0:8}…"

H=(-H "tenant-id: $TENANT" -H "Authorization: Bearer $TOKEN")

# ---------------------------------------------------------------- 三个流程
#   key | 名称 | 分类 code | BPMN 文件
ROWS=(
  "project-approve|立项审批|PROJECT|project-approve.bpmn20.xml"
  "payment-approve|进度款审批|FINANCE|payment-approve.bpmn20.xml"
  "requisition-approve|材料申领审批|MATERIAL|requisition-approve.bpmn20.xml"
)

FAIL=0
for row in "${ROWS[@]}"; do
  IFS='|' read -r key name category file <<< "$row"
  step "部署 $name（key=$key, category=$category）"

  bpmn="$BPMN_DIR/$file"
  [ -f "$bpmn" ] || { echo "  ✗ 文件不存在：$bpmn"; FAIL=$((FAIL+1)); continue; }

  # 1) 建流程模型（已存在则复用）
  payload=$(python3 - "$bpmn" "$key" "$name" "$category" <<'PY'
import json, sys
bpmn, key, name, category = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
xml = open(bpmn, encoding="utf-8").read()
print(json.dumps({
    "key": key, "name": name, "category": category,
    "modelType": 10,          # BpmModelTypeEnum.BPMN
    "formType": 20,           # BpmModelFormTypeEnum.CUSTOM（业务自定义表单）
    "formCustomCreatePath": "",
    "formCustomViewPath": "",
    "description": name,
    "visible": True,
    "bpmnXml": xml,
}, ensure_ascii=False))
PY
)
  create=$(curl -s -m 20 -X POST "$GATEWAY/admin-api/bpm/model/create" \
    "${H[@]}" -H "Content-Type: application/json; charset=utf-8" \
    --data-binary "$payload")
  ccode=$(echo "$create" | grep -o '"code":[-0-9]*' | head -1 | cut -d: -f2)
  model_id=$(echo "$create" | grep -o '"data":"[^"]*' | cut -d'"' -f4)

  if [ "$ccode" = "0" ]; then
    ok "模型创建 modelId=${model_id:0:8}…"
  else
    # 1009002000 = MODEL_KEY_EXISTS，复用已有模型
    if [ "$ccode" = "1009002000" ]; then
      model_id=$(curl -s -m 15 "${H[@]}" \
        "$GATEWAY/admin-api/bpm/model/list?name=$(python3 -c "import urllib.parse,sys;print(urllib.parse.quote('$name'))")" \
        | grep -o '"id":"[^"]*' | head -1 | cut -d'"' -f4)
      ok "模型已存在，复用 modelId=${model_id:0:8}…"
    else
      echo "  ✗ 创建失败 code=$ccode $(echo "$create" | head -c 150)"
      FAIL=$((FAIL+1)); continue
    fi
  fi

  [ -z "$model_id" ] && { echo "  ✗ 未取到 modelId"; FAIL=$((FAIL+1)); continue; }

  # 2) 部署为流程定义
  deploy=$(curl -s -m 20 -X POST "$GATEWAY/admin-api/bpm/model/deploy?id=$model_id" "${H[@]}")
  dcode=$(echo "$deploy" | grep -o '"code":[-0-9]*' | head -1 | cut -d: -f2)
  if [ "$dcode" = "0" ]; then
    ok "流程定义部署成功"
  else
    echo "  ✗ 部署失败 code=$dcode $(echo "$deploy" | head -c 150)"
    FAIL=$((FAIL+1))
  fi
done

# ---------------------------------------------------------------- 复核
step "复核已部署的流程定义"
curl -s -m 15 "${H[@]}" "$GATEWAY/admin-api/bpm/process-definition/list?suspensionState=1" \
  | python3 -c '
import json,sys
try:
    d = json.load(sys.stdin)["data"] or []
except Exception:
    print("  （无法解析响应）"); raise SystemExit
for x in d:
    print("  - %-22s v%s  %s" % (x.get("key"), x.get("version"), x.get("name")))
print("  共 %d 个激活中的流程定义" % len(d))
' 2>/dev/null

step "完成"
[ "$FAIL" = 0 ] && printf '  \033[32m全部部署成功\033[0m\n' && exit 0
printf '  \033[31m%d 个流程部署失败\033[0m\n' "$FAIL"
exit 1
