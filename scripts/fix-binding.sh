#!/bin/bash
# =============================================================================
# 修正服务绑定地址并全量重启（一次性事故修复脚本）
#
# 【问题】之前给非 gateway 服务加 --server.address=127.0.0.1，导致：
#   · 服务实际监听 127.0.0.1:48082（只有本机能连）
#   · 但注册到 Nacos 的仍是内网 IP:<port>
#   · 其他服务从 Nacos 拿到 内网IP:<port> → Connection refused
#
# 【正确做法】二选一：
#   方案 A（推荐，现行）：绑定 0.0.0.0，靠**云防火墙**限制外部访问
#     · 服务监听 0.0.0.0:48082，Nacos 注册内网IP:48082 → 匹配 ✅
#     · 公网访问被云防火墙拦截（只放行 22/80）
#     · 这是 Yudao 基座的默认行为，也是标准做法
#   方案 B：绑定 0.0.0.0，但用 Nacos 的 ip 参数指定注册 IP（复杂且易错，不推荐）
#
# 本脚本会全量重启所有服务，日常部署请用 dev-deploy.sh <模块>。
# 用法：bash scripts/fix-binding.sh
# =============================================================================
set -u

cd "$(dirname "$0")/.." || exit 1
base=$(pwd)

# shellcheck disable=SC1091
. "$(dirname "$0")/services.conf"

# shellcheck disable=SC1091
source docker/.env

echo "===== 停止全部服务 ====="
bash scripts/start-services.sh --stop
sleep 3

echo ""
echo "===== 按正确方式重启（绑定 0.0.0.0，不指定 server.address）====="
echo "  启动顺序与 JVM 参数由 start-services.sh 统一控制，这里只做顺序确认串行启动"
for row in "${SERVICES[@]}"; do
  IFS='|' read -r name pl port heap _probe _how <<< "$row"
  name=$(echo "$name" | xargs); pl=$(echo "$pl" | xargs)
  if [ ! -f "$(service_jar "$name" "$pl")" ]; then
    echo "  [$name] ⚠️ jar 不存在，跳过"
    continue
  fi
  bash scripts/start-services.sh "$name"
done

echo ""
echo "===== 验证 Nacos 注册与监听一致 ====="
for row in "${SERVICES[@]}"; do
  IFS='|' read -r name pl port heap _probe _how <<< "$row"
  name=$(echo "$name" | xargs); port=$(echo "$port" | xargs)
  svc="$(basename "$(service_jar "$name" "$pl")" .jar)"
  ip=$(curl -s "http://127.0.0.1:8848/nacos/v1/ns/instance/list?serviceName=$svc" 2>/dev/null \
    | grep -oE '"ip":"[^"]+"' | head -1 | cut -d'"' -f4)
  listen=$(ss -tln 2>/dev/null | awk -v p=":$port" '$4 ~ p {print $4}' | head -1)
  echo "  $name (:${port:-n/a}) → Nacos注册:${ip:-未注册}  监听:${listen:-无}"
done

echo ""
echo "===== 登录链路（经网关，看响应体 code）====="
bash scripts/check-health.sh gateway

echo ""
free -m | awk 'NR==2{printf "内存: 已用 %dMB / 可用 %dMB\n", $3, $7}'
