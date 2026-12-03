#!/bin/bash
cd ~/buildcloud || exit 1
echo "=== bpm 日志最后的错误 ==="
tail -60 logs/bpm.out.log 2>/dev/null | grep -iE "error|exception|caused by|failed" | head -8
echo
echo "=== 日志文件时间与大小 ==="
ls -lh logs/bpm.out.log 2>/dev/null
echo
echo "=== bpm 是否配了自动建表（flowable.database-schema-update）==="
grep -rn "database-schema-update\|flowable" yudao-module-bpm/yudao-module-bpm-server/src/main/resources/application*.yaml 2>/dev/null | head -5
echo
echo "=== 对比：system 是怎么建表的（看它有没有自动建表）==="
grep -rn "schema\|initialize" yudao-module-system/yudao-module-system-server/src/main/resources/application.yaml 2>/dev/null | head -3
