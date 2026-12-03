#!/bin/bash
# 云端按规范拉取 main（只拉不推）
set -e
cd ~/buildcloud || exit 1

echo "=== 拉取前 ==="
git log --oneline -1
git status --short | head -3

echo
echo "=== 配置远端（如未配置）==="
if ! git remote get-url origin >/dev/null 2>&1; then
  git remote add origin https://github.com/zzzc411/buildcloud.git
  echo "  已添加 origin"
else
  echo "  已存在: $(git remote get-url origin)"
fi

echo
echo "=== 拉取 main ==="
git fetch origin main 2>&1 | tail -3

# 服务器基线提交与远端历史不同源，采用 reset 到远端（服务器无未提交改动，安全）
echo
echo "=== 对齐到 origin/main ==="
git reset --hard origin/main 2>&1 | tail -2

echo
echo "=== 拉取后 ==="
git log --oneline -1
echo "工作区: $(git status --porcelain | wc -l) 个改动"
