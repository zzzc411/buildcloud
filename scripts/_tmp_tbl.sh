#!/bin/bash
cd ~/buildcloud || exit 1
set -a; source docker/.env 2>/dev/null; set +a
DB=ruoyi-vue-pro
q() { docker exec -i bc-mysql mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --default-character-set=utf8mb4 -t -e "$1" 2>/dev/null; }

echo "=== 库里实际有哪些 bc_ 表 ==="
q "SELECT table_name, table_rows FROM information_schema.tables
   WHERE table_schema='$DB' AND table_name LIKE 'bc\_%' ORDER BY table_name;"

echo
echo "=== 库里有 bpm / act / flowable 相关的表吗 ==="
q "SELECT table_name FROM information_schema.tables
   WHERE table_schema='$DB' AND (table_name LIKE 'act\_%' OR table_name LIKE 'bpm\_%' OR table_name LIKE '%flowable%')
   ORDER BY table_name LIMIT 30;"

echo
echo "=== 当前连接的库 ==="
q "SELECT DATABASE() AS cur, @@version AS ver;"
