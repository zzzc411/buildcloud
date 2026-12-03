#!/bin/bash
cd ~/buildcloud || exit 1
set -a; source docker/.env 2>/dev/null; set +a
BASE=http://127.0.0.1
TOKEN=$(curl -s -m 15 -X POST "$BASE/admin-api/system/auth/login" \
  -H "Content-Type: application/json" -H "tenant-id: 1" \
  -d '{"tenantName":"zzc","username":"admin","password":"admin123"}' \
  | grep -o '"accessToken":"[^"]*' | cut -d'"' -f4)
H=(-H "tenant-id: 1" -H "Authorization: Bearer $TOKEN")

echo "=== 501 的具体响应体 ==="
curl -s -m 15 "${H[@]}" "$BASE/admin-api/bpm/category/simple-list" | head -c 400
echo
echo
echo "=== 400 的具体响应体 ==="
curl -s -m 15 "${H[@]}" "$BASE/admin-api/bpm/process-definition/list" | head -c 300
echo
echo
echo "=== bpm 日志里的错误 ==="
grep -iE "error|exception|501|not implement|flowable" ~/buildcloud/logs/bpm.out.log 2>/dev/null | grep -v "^.*DEBUG" | tail -12
echo
echo "=== Flowable 是否真的启用了（看日志）==="
grep -iE "flowable|activiti" ~/buildcloud/logs/bpm.out.log 2>/dev/null | tail -6
