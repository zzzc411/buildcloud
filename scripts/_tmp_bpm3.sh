#!/bin/bash
cd ~/buildcloud || exit 1
echo "=== bpm 日志中的致命错误（APPLICATION FAILED / BeanCreation）==="
grep -nE "APPLICATION FAILED TO START|BeanCreationException|UnsatisfiedDependency|Caused by:|Description:|Action:" logs/bpm.out.log 2>/dev/null | head -20

echo
echo "=== 日志开头 30 行（看启动到哪一步）==="
head -30 logs/bpm.out.log 2>/dev/null

echo
echo "=== 是否有 Started 成功标志 ==="
grep -c "Started .*Application" logs/bpm.out.log 2>/dev/null
