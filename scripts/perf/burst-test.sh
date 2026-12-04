#!/bin/bash
# Why did rules not fire? Check whether Nacos dataId existed at gateway startup and whether Nacos rules override local rules.
# Also key question: is the gateway actually behind Sentinel at all for the login route? Test with a manual burst of 30 curls in 1s.
echo "=== 30 concurrent curls in ~1s (should exceed 10 QPS/IP login limit) ==="
T0=$(date +%s%N)
for i in $(seq 1 30); do
  curl -s -m 10 -o /dev/null -w '%{http_code}\n' -X POST http://127.0.0.1:48080/admin-api/system/auth/login \
    -H 'Content-Type: application/json' -H 'tenant-id: 1' \
    -d '{"username":"perfuser","password":"wrongpass"}' &
done
wait
T1=$(date +%s%N)
echo "elapsed_ms=$(( (T1-T0)/1000000 ))"
