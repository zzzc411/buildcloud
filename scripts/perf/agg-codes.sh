#!/bin/bash
# Aggregate login + stock response codes from gateway access log during stress window
LOG=~/buildcloud/logs/gateway.out.log
# access logs are multi-line JSON; extract code lines following login requests
python3 - <<'EOF'
import re
codes_login = {}
codes_stock = {}
count = {}
cur_url = None
with open('/home/ubuntu/buildcloud/logs/gateway.out.log', errors='ignore') as f:
    for line in f:
        m = re.search(r'"requestUrl" : "([^"]+)"', line)
        if m:
            cur_url = m.group(1)
        m2 = re.search(r'"code" : (\d+)', line)
        if m2 and cur_url:
            key = 'login' if 'auth/login' in cur_url else ('stock' if 'stock/get' in cur_url else None)
            if key:
                c = m2.group(1)
                d = codes_login if key == 'login' else codes_stock
                d[c] = d.get(c, 0) + 1
print("LOGIN codes:", codes_login)
print("STOCK codes:", codes_stock)
EOF
