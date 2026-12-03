#!/bin/bash
cd ~/buildcloud || exit 1
set -a; source docker/.env 2>/dev/null; set +a

echo "=== docker/.env 里的 MySQL 凭据 ==="
echo "  MYSQL_USER=${MYSQL_USER:-（未设置）}"
echo "  MYSQL_PASSWORD 长度=${#MYSQL_PASSWORD}"
echo "  MYSQL_DATABASE=${MYSQL_DATABASE:-（未设置）}"

echo
echo "=== 实测该密码能否登录（从宿主机连 13306）==="
docker exec -i bc-mysql mysql -uyudao -p"$MYSQL_PASSWORD" -e "SELECT 'yudao 登录成功' AS r;" 2>&1 | grep -v Warning
docker exec -i bc-mysql mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -e "SELECT 'root 登录成功';" 2>/dev/null

echo
echo "=== 对比：其他服务用的密码（从进程环境读不到，看 local.yaml）==="
echo "--- start-services.sh 如何注入密码 ---"
grep -n "MYSQL_PASSWORD\|MYSQL_USER" scripts/start-services.sh | head -6

echo
echo "=== bpm 的 local.yaml 里的 datasource ==="
find yudao-module-bpm -name "application-local.yaml" 2>/dev/null | head -1 | xargs grep -n "password\|username\|url:" 2>/dev/null | head -8
