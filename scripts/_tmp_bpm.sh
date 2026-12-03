#!/bin/bash
cd ~/buildcloud || exit 1
set -a; source docker/.env 2>/dev/null; set +a
DB=ruoyi-vue-pro
q() { docker exec -i bc-mysql mysql -uroot -p"$MYSQL_ROOT_PASSWORD" --default-character-set=utf8mb4 -t -e "$1" 2>/dev/null; }

echo "=== 已部署的流程定义（自研三条链路）==="
q "SELECT id, name, \`key\`, version, suspension_state, deployment_id
   FROM \`$DB\`.act_re_procdef
   WHERE \`key\` IN ('project-approve','payment-approve','requisition-approve');"

echo
echo "=== BPM 相关表数据量 ==="
for t in act_re_procdef act_re_deployment act_ru_task act_hi_procinst bpm_process_definition_info bpm_task; do
  n=$(docker exec -i bc-mysql mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -e "SELECT COUNT(*) FROM \`$DB\`.$t;" 2>/dev/null)
  printf "  %-30s %s\n" "$t" "${n:-表不存在}"
done

echo
echo "=== 自研单据的审批状态分布 ==="
q "SELECT 'bc_project' AS t, status, COUNT(*) AS cnt FROM \`$DB\`.bc_project GROUP BY status
   UNION ALL SELECT 'bc_contract', status, COUNT(*) FROM \`$DB\`.bc_contract GROUP BY status
   UNION ALL SELECT 'bc_requisition', status, COUNT(*) FROM \`$DB\`.bc_requisition GROUP BY status;"

echo
echo "=== 有多少单据已有 processInstanceId（真正跑过流程的）==="
q "SELECT 'bc_project' AS t, COUNT(*) AS total, COUNT(process_instance_id) AS with_pid FROM \`$DB\`.bc_project
   UNION ALL SELECT 'bc_contract', COUNT(*), COUNT(process_instance_id) FROM \`$DB\`.bc_contract
   UNION ALL SELECT 'bc_requisition', COUNT(*), COUNT(process_instance_id) FROM \`$DB\`.bc_requisition;"
