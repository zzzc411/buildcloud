#!/bin/bash
# Phase 4 resilience perf: Group B (rate limiting) on cloud, via ab
set -u
RES=/tmp/perf-results
mkdir -p $RES
GW=http://127.0.0.1:48080
LOGIN_URL=$GW/admin-api/system/auth/login
STOCK_URL=$GW/admin-api/buildcloud-material/stock/get?id=1

echo '{"username":"perfuser","password":"wrongpass"}' > $RES/login-body.json

# --- Group B1: login (limit 10 QPS/IP) ---
for c in 50 100 200 300; do
  echo "===== LOGIN c=$c n=2000 =====" | tee -a $RES/summary.txt
  ab -n 2000 -c $c -p $RES/login-body.json -T application/json \
     -H 'tenant-id: 1' $LOGIN_URL > $RES/login-c$c.txt 2>&1
  grep -E 'Time taken|Complete requests|Failed requests|Non-2xx|Requests per second|Time per request|  50%|  95%|  99%' $RES/login-c$c.txt | tee -a $RES/summary.txt
  bash ~/buildcloud/scripts/check-health.sh 2>&1 | grep -E '^结果|❌'
done

# --- Group B2: stock query (limit 100 QPS/IP), needs token ---
LOGIN=$(curl -s -m 10 -X POST $LOGIN_URL -H 'Content-Type: application/json' -H 'tenant-id: 1' \
  -d '{"username":"admin","password":"admin123"}')
TOKEN=$(echo "$LOGIN" | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
echo "TOKEN=${TOKEN:0:8}..." | tee -a $RES/summary.txt
if [ -z "$TOKEN" ]; then echo "NO TOKEN, abort stock" | tee -a $RES/summary.txt; exit 1; fi

# sanity: single stock request
curl -s -m 10 -H "Authorization: Bearer $TOKEN" -H 'tenant-id: 1' "$STOCK_URL" | head -c 300 | tee -a $RES/summary.txt
echo "" | tee -a $RES/summary.txt

for c in 50 100 200 300; do
  echo "===== STOCK c=$c n=3000 =====" | tee -a $RES/summary.txt
  ab -n 3000 -c $c -H "Authorization: Bearer $TOKEN" -H 'tenant-id: 1' \
     "$STOCK_URL" > $RES/stock-c$c.txt 2>&1
  grep -E 'Time taken|Complete requests|Failed requests|Non-2xx|Requests per second|Time per request|  50%|  95%|  99%' $RES/stock-c$c.txt | tee -a $RES/summary.txt
  bash ~/buildcloud/scripts/check-health.sh 2>&1 | grep -E '^结果|❌'
done

# --- 429 response-body confirmation: burst of 50 concurrent curls on login ---
echo "===== 429 BODY SAMPLE (50 concurrent) =====" | tee -a $RES/summary.txt
for i in $(seq 1 50); do
  curl -s -m 10 -o /dev/null -w '%{http_code} ' -X POST $LOGIN_URL \
    -H 'Content-Type: application/json' -H 'tenant-id: 1' \
    -d '{"username":"perfuser","password":"wrongpass"}' &
done > $RES/codes.txt 2>&1
wait
sort $RES/codes.txt | tr ' ' '\n' | grep -E '^[0-9]+$' | sort | uniq -c | tee -a $RES/summary.txt
# grab one 429 body
curl -s -m 10 -w '\nHTTP:%{http_code}\n' -X POST $LOGIN_URL -H 'Content-Type: application/json' \
  -H 'tenant-id: 1' -d '{"username":"perfuser","password":"wrongpass"}' > $RES/one-429-body.txt
# to make sure we catch a 429 body, fire 30 more and keep any 429
for i in $(seq 1 30); do
  (BODY=$(curl -s -m 10 -w '|%{http_code}' -X POST $LOGIN_URL -H 'Content-Type: application/json' -H 'tenant-id: 1' -d '{"username":"perfuser","password":"wrongpass"}'); case "$BODY" in *\|429) echo "$BODY" >> $RES/real-429-body.txt;; esac) &
done
wait
echo "===== free -m =====" | tee -a $RES/summary.txt
free -m | tee -a $RES/summary.txt
echo DONE
