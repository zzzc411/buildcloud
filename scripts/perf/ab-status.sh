#!/bin/bash
# Aggregate httpStatus for ApacheBench requests in gateway log
python3 - <<'EOF'
import re
from collections import Counter
cur = None
c = Counter()
for line in open('/home/ubuntu/buildcloud/logs/gateway.out.log', errors='ignore'):
    if '"requestHeaders"' in line and 'ApacheBench' in line:
        cur = True
        continue
    if cur:
        m = re.search(r'"httpStatus" : "([^"]+)"', line)
        if m:
            c[m.group(1)] += 1
            cur = None
print("ApacheBench httpStatus distribution:", dict(c))
EOF
