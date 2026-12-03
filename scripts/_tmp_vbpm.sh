#!/bin/bash
cd ~/buildcloud || exit 1
set -a; source docker/.env 2>/dev/null; set +a
DB=ruoyi-vue-pro
q() { docker exec -i bc-mysql mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --default-character-set=utf8mb4 -t -e "$1" 2>/dev/null; }

BASE=http://127.0.0.1
TOKEN=$(curl -s -m 15 -X POST "$BASE/admin-api/system/auth/login" \
  -H "Content-Type: application/json" -H "tenant-id: 1" \
  -d '{"tenantName":"zzc","username":"admin","password":"admin123"}' \
  | grep -o '"accessToken":"[^"]*' | cut -d'"' -f4)
H=(-H "tenant-id: 1" -H "Authorization: Bearer $TOKEN")

echo "=== 1. Flowable 是否自动建表 ==="
q "SELECT COUNT(*) AS act_table_count FROM information_schema.tables
   WHERE table_schema='$DB' AND table_name LIKE 'act\_%';"
q "SELECT table_name FROM information_schema.tables
   WHERE table_schema='$DB' AND table_name LIKE 'bpm\_%' ORDER BY table_name;"

echo
echo "=== 2. bpm 接口实测 ==="
chk() {
  local name="$1" url="$2"
  local t0=$(date +%s%N)
  local resp=$(curl -s -m 15 "${H[@]}" "$BASE$url")
  local t1=$(date +%s%N)
  local code=$(echo "$resp" | grep -o '"code":[-0-9]*' | head -1 | cut -d: -f2)
  printf '  %-26s code=%-5s %4s ms\n' "$name" "${code:-N/A}" $(( (t1-t0)/1000000 ))
}
chk "流程分类列表" "/admin-api/bpm/category/simple-list"
chk "流程模型分页" "/admin-api/bpm/model/page?pageNo=1&pageSize=10"
chk "流程定义列表" "/admin-api/bpm/process-definition/list"
chk "我的流程"     "/admin-api/bpm/process-instance/my-page?pageNo=1&pageSize=10"
chk "待办任务"     "/admin-api/bpm/task/todo-page?pageNo=1&pageSize=10"

echo
echo "=== 3. 自研 BPMN 是否已部署 ==="
q "SELECT id, name, \`key\`, version, suspension_state FROM \`$DB\`.act_re_procdef;" 2>/dev/null

echo
echo "=== 4. 内存 ==="
free -m | sed -n '2p'
