# 筑云 BuildCloud · 服务器部署手册

| 项 | 内容 |
| --- | --- |
| 版本 | v1.0（2026-12-03） |
| 目标环境 | 腾讯云轻量 4核8G / Ubuntu 22.04 |
| 适用读者 | 部署者本人（含日后回滚操作） |

---

## 1. 部署前必须知道的 5 件事

### 1.1 更新代码不必每次打包上传

这是最容易误解的一点。三种方式：

| 方式 | 操作 | 传输量 | 耗时 | 何时用 |
| --- | --- | --- | --- | --- |
| **① Git 拉取 + 服务器构建** | `git pull` + `mvn package` | **几十 KB**（只传 diff） | 5-10 min | **日常迭代（推荐）** |
| ② 本地构建 + 传 jar | 本地 `mvn package` + `scp` | 150-220 MB/jar | 3-5 min | 服务器编译太慢 / 网络好 |
| ③ 全量打包上传 | `tar` 整个项目 + `scp` | 约 40 MB | 1-2 min | **仅首次部署** |

**为什么推荐 ①**：

```
改一行代码 → git push（几 KB）→ 服务器 git pull → mvn 重新编译 → 重启服务
```

对比 ②：

```
改一行代码 → 本地 mvn（3min）→ 传 150MB jar（2min）→ 服务器重启
```

**只有首次部署**才需要 ③（全量上传），因为服务器上从 GitHub clone 反而更慢（国内网络）。

### 1.2 内存是硬约束，必须做取舍

4核8G 跑「8 个 Java 服务 + 8 个中间件」非常紧：

| 组件 | 内存需求 | 可优化到 |
| --- | --- | --- |
| 中间件（MySQL/Redis/Nacos/MQ/Seata/PG） | 约 4.0 GB | **2.5 GB**（调小缓冲） |
| 8 个 Java 服务 | 4.0 GB（各 512M） | **3.0 GB**（各 384M） |
| 前端静态文件 + Nginx | 50 MB | 50 MB |
| 系统 + Docker 自身 | 500 MB | 500 MB |
| **合计** | **8.5 GB** ❌ | **6.05 GB** ✅ |

**必须做**：加 4GB Swap 兜底（见 §3.2）。

### 1.3 服务启动顺序不能乱

```
中间件（MySQL → Redis → Nacos → RocketMQ → Seata → PG）
    ↓ 等健康检查通过
基座服务（system → infra → bpm）
    ↓
网关（gateway）
    ↓
自研服务（project / material / report / ai）
```

**原因**：服务启动时会向 Nacos 注册并拉取配置，Nacos 没起来会启动失败；网关会订阅服务列表，服务先起网关会路由不到。

### 1.4 首次启动会失败几次，是正常的

常见原因（按出现概率排序）：

| 现象 | 原因 | 解法 |
| --- | --- | --- |
| `Access denied for user` | 环境变量没注入 | 启动前 `source docker/.env` |
| `No such service: seata` | 服务名写错 | 实际是 `seata-server` |
| `Cannot connect to Nacos` | Nacos 未就绪 | 等健康检查通过再启动服务 |
| 端口占用 | 上次进程没杀干净 | `pkill -f java` |

### 1.5 敏感信息不进仓库

| 文件 | 是否提交 | 说明 |
| --- | --- | --- |
| `docker/.env` | ❌ **不提交** | 中间件密码，gitignore |
| `docker/.env.template` | ✅ 提交 | 占位符模板 |
| `application-local.yaml` | ❌ **不提交** | API Key，gitignore |

**首次部署必须手动创建** `docker/.env`（见 §3.1）。

---

## 2. 服务器初始化（只做一次）

### 2.1 系统检查

```bash
# 确认系统版本（必须 Ubuntu 22.04）
lsb_release -a

# 确认资源
nproc              # 应为 4
free -h            # 应 ≈ 7.6 GB
df -h /            # 应 ≈ 118 GB
```

### 2.2 配置 Swap（**关键，防 OOM**）

```bash
# 创建 4GB swap
sudo fallocate -l 4G /swapfile
sudo chmod 600 /swapfile
sudo mkswap /swapfile
sudo swapon /swapfile

# 开机自动挂载
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

# 调低 swappiness：优先用内存，swap 只做兜底
# 默认 60 会让系统过早用 swap，导致 Java 服务变慢
sudo sysctl vm.swappiness=10
echo 'vm.swappiness=10' | sudo tee -a /etc/sysctl.conf

# 验证
free -h   # Swap 行应显示 4.0Gi
```

### 2.3 安装 Docker

```bash
# 用阿里云镜像源（国内直连 docker.com 很慢）
sudo apt-get update
sudo apt-get install -y ca-certificates curl gnupg lsb-release

curl -fsSL https://mirrors.aliyun.com/docker-ce/linux/ubuntu/gpg | \
  sudo gpg --dearmor -o /usr/share/keyrings/docker-archive-keyring.gpg

echo "deb [arch=$(dpkg --print-architecture) signed-by=/usr/share/keyrings/docker-archive-keyring.gpg] \
https://mirrors.aliyun.com/docker-ce/linux/ubuntu $(lsb_release -cs) stable" | \
  sudo tee /etc/apt/sources.list.d/docker.list > /dev/null

sudo apt-get update
sudo apt-get install -y docker-ce docker-ce-cli containerd.io \
  docker-buildx-plugin docker-compose-plugin

# 免 sudo（需重新登录生效）
sudo usermod -aG docker $USER
sudo systemctl enable docker && sudo systemctl start docker
```

### 2.4 配置镜像加速（**关键，否则拉镜像极慢**）

```bash
sudo mkdir -p /etc/docker
sudo tee /etc/docker/daemon.json <<'EOF'
{
  "registry-mirrors": [
    "https://docker.m.daocloud.io",
    "https://dockerproxy.cn",
    "https://docker.1panel.live"
  ],
  "log-driver": "json-file",
  "log-opts": { "max-size": "50m", "max-file": "3" }
}
EOF

sudo systemctl daemon-reload && sudo systemctl restart docker

# 验证（应列出 3 个镜像源）
docker info | grep -A4 "Registry Mirrors"
```

> **log-opts 为什么重要**：不加这个，容器日志会无限增长，跑几个月能吃掉几十 GB 磁盘。

### 2.5 安装 JDK 17 与 Maven

```bash
sudo apt-get install -y openjdk-17-jdk maven git

# 验证
java -version    # 应为 17.x
mvn -version
```

---

## 3. 首次部署（只做一次）

### 3.1 上传代码并配置环境变量

**方式 A：本地打包上传（推荐首次用）**

```powershell
# 在本地 Windows 执行
cd D:\project\buildcloud

# 打包（排除 target / node_modules / .git / data）
tar -czf "$env:TEMP\bc.tar.gz" --exclude='*/target/*' --exclude='*/node_modules/*' --exclude='*/.git/*' --exclude='*/data/*' buildcloud-module-* yudao-* sql docker pom.xml

# 上传
scp "$env:TEMP\bc.tar.gz" ubuntu@43.139.148.109:~/buildcloud.tar.gz
```

```bash
# 在服务器执行
mkdir -p ~/buildcloud && cd ~/buildcloud
tar -xzf ~/buildcloud.tar.gz
```

**方式 B：服务器 git clone**

```bash
cd ~
git clone https://github.com/zzzc411/buildcloud.git
cd buildcloud
```

### 3.2 创建环境变量文件（**必须手动做，不进仓库**）

```bash
cd ~/buildcloud/docker
cp .env.template .env
nano .env
```

**必填项**（`docker/.env`）：

```ini
# 数据库密码（自己设强密码，至少 16 位）
MYSQL_ROOT_PASSWORD=<强密码>
REDIS_PASSWORD=<强密码>
POSTGRES_PASSWORD=<强密码>

# 对外暴露的端口（云服务器默认 3006 避免和已有服务冲突）
MYSQL_PORT=13306
REDIS_PORT=16379
POSTGRES_PORT=15432
```

**验证 .env 已生效**：

```bash
source ~/buildcloud/docker/.env
echo $MYSQL_ROOT_PASSWORD   # 应显示密码
```

**AI 配置**（`application-local.yaml`，同样不进仓库）：

```bash
# 复制模板
cp buildcloud-module-ai/buildcloud-module-ai-server/src/main/resources/application-local.yaml.template \
   buildcloud-module-ai/buildcloud-module-ai-server/src/main/resources/application-local.yaml

# 填入 DashScope Key
nano buildcloud-module-ai/buildcloud-module-ai-server/src/main/resources/application-local.yaml
```

### 3.3 启动中间件

```bash
cd ~/buildcloud
source docker/.env

# 启动全部中间件
docker compose -f docker/middleware.yaml up -d

# 等待健康（约 60 秒）
watch -n 5 'docker ps --format "{{.Names}}\t{{.Status}}"'
```

**预期**：8 个容器全部 `(healthy)`

| 容器 | 端口 | 用途 |
| --- | --- | --- |
| bc-mysql | 13306 | 业务主库 |
| bc-redis | 16379 | 缓存 + Lua 预扣 |
| bc-nacos | 8848 | 注册中心 + 配置 |
| bc-rmq-namesrv | 9876 | MQ 名称服务 |
| bc-rmq-broker | 10911 | MQ 消息代理 |
| bc-seata | 8091 | 分布式事务 |
| bc-postgres | 15432 | 向量库 |
| bc-xxl-job-admin | 8080 | 定时任务 |

### 3.4 初始化数据库

```bash
cd ~/buildcloud
source docker/.env

# 按顺序导入（顺序不能乱：后面的依赖前面的表）
for f in sql/mysql/ruoyi-vue-pro.sql \
         sql/buildcloud/01-project.sql \
         sql/buildcloud/02-menu.sql \
         sql/buildcloud/03-contract.sql \
         sql/buildcloud/07-material.sql \
         sql/buildcloud/10-reconcile-log.sql \
         sql/buildcloud/11-undo-log.sql \
         sql/buildcloud/12-project-cost.sql \
         sql/buildcloud/13-stock-log-sharding.sql \
         sql/buildcloud/15-report-job.sql \
         sql/buildcloud/19-frontend-menu.sql; do
  echo "导入 $f ..."
  docker exec -i -e MYSQL_PWD=$MYSQL_ROOT_PASSWORD bc-mysql \
    mysql -uroot ruoyi-vue-pro < $f
done
```

**PostgreSQL（向量库）**：

```bash
docker exec -i -e PGPASSWORD=$POSTGRES_PASSWORD bc-postgres \
  psql -U buildcloud -d buildcloud < sql/buildcloud/16-ai-pgvector.sql
```

**验证**：

```bash
docker exec -e MYSQL_PWD=$MYSQL_ROOT_PASSWORD bc-mysql \
  mysql -uroot -N -B ruoyi-vue-pro -e "
    SELECT COUNT(*) AS menus FROM system_menu;
    SELECT id, name FROM system_menu WHERE parent_id=0 ORDER BY sort;"
```

**预期**：菜单 275 条，顶级菜单 8 个

### 3.5 编译后端

```bash
cd ~/buildcloud

# 首次编译（约 8-12 分钟，4 核）
mvn -B -ntp -DskipTests clean package
```

**内存不足时**（编译 OOM）：

```bash
# 限制 Maven 内存，并串行编译（不用 -T 多线程）
export MAVEN_OPTS="-Xmx1024m"
mvn -B -ntp -DskipTests -Dmaven.compiler.fork=false clean package
```

**产物位置**：

```
buildcloud-module-project/buildcloud-module-project-server/target/*.jar
buildcloud-module-material/buildcloud-module-material-server/target/*.jar
buildcloud-module-report/buildcloud-module-report-server/target/*.jar
buildcloud-module-ai/buildcloud-module-ai-server/target/*.jar
yudao-gateway/target/*.jar
yudao-module-system/yudao-module-system-server/target/*.jar
...
```

### 3.6 配置 JVM 参数（**8G 内存的关键**）

创建启动脚本 `~/buildcloud/scripts/start-all.sh`：

```bash
#!/bin/bash
# 筑云服务启动脚本（适配 4核8G）

set -e
cd "$(dirname "$0")/.."
source docker/.env

export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
JAVA=$JAVA_HOME/bin/java

# 统一 JVM 参数：384M 堆 + G1 + 快速 OOM 转储
JVM_OPTS="-Xms256m -Xmx384m -XX:+UseG1GC -XX:MaxGCPauseMillis=200 \
          -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/tmp/heapdump"

start_service() {
  local name=$1
  local jar=$2
  local port=$3

  if lsof -Pi :$port -sTCP:LISTEN -t >/dev/null 2>&1; then
    echo "[$name] 端口 $port 已占用，跳过"
    return
  fi

  echo "[$name] 启动中（port=$port）..."
  nohup $JAVA $JVM_OPTS -jar "$jar" \
    --spring.profiles.active=local \
    > "logs/$name.out.log" 2>&1 &

  echo "[$name] PID=$!"
}

mkdir -p logs

# ---- 基座服务 ----
start_service system  yudao-module-system/yudao-module-system-server/target/*.jar              48081
sleep 20
start_service infra   yudao-module-infra/yudao-module-infra-server/target/*.jar                48082
start_service bpm     yudao-module-bpm/yudao-module-bpm-server/target/*.jar                    48083
sleep 15
start_service gateway yudao-gateway/target/*.jar                                               48080
sleep 10

# ---- 自研服务 ----
start_service project  buildcloud-module-project/buildcloud-module-project-server/target/*.jar   48084
start_service material buildcloud-module-material/buildcloud-module-material-server/target/*.jar 48085
start_service report   buildcloud-module-report/buildcloud-module-report-server/target/*.jar     48086
start_service ai       buildcloud-module-ai/buildcloud-module-ai-server/target/*.jar             48087

echo ""
echo "全部服务已启动，用 scripts/check-health.sh 验证"
```

**为什么是 384M 堆**：
- 8 个服务 × 384M = 3.0 GB，加上中间件 2.5GB 和系统 0.5GB = **6.0 GB**，留 1.5GB 余量
- 384M 对演示场景足够（业务逻辑轻，主要是框架开销）
- **不要设 512M**：8 × 512M = 4GB，会挤爆

### 3.7 启动服务

```bash
chmod +x ~/buildcloud/scripts/start-all.sh
cd ~/buildcloud
bash scripts/start-all.sh
```

**首次启动约 3-5 分钟**（8 个 JVM 依次启动）

**监控启动过程**：

```bash
# 实时看某个服务日志
tail -f logs/system.out.log

# 看所有服务的启动状态
grep -l "Started.*Application" logs/*.out.log
```

### 3.8 健康检查脚本

创建 `~/buildcloud/scripts/check-health.sh`：

```bash
#!/bin/bash
# 服务健康检查

check() {
  local name=$1 port=$2
  local code=$(curl -s -o /dev/null -w "%{http_code}" --max-time 3 \
    "http://127.0.0.1:$port/admin-api/system/auth/login" 2>/dev/null)
  if [ "$code" = "200" ] || [ "$code" = "401" ] || [ "$code" = "405" ]; then
    echo "✅ $name (:$port)  健康"
  else
    echo "❌ $name (:$port)  HTTP $code"
  fi
}

echo "=== 服务健康检查 ==="
check gateway  48080
check system   48081
check infra    48082
check bpm      48083
check project  48084
check material 48085
check report   48086
check ai       48087

echo ""
echo "=== 内存占用 ==="
free -h
```

### 3.9 部署前端

**方式 A：构建静态文件 + Nginx**（推荐生产）

```bash
# 在服务器上构建（需要 Node）
cd ~/buildcloud/yudao-ui/yudao-ui-admin-vue3
npm install -g pnpm
pnpm install --ignore-scripts
pnpm build:prod

# 产物在 dist/
ls -lh dist/
```

**方式 B：本地构建后上传**（服务器内存紧张时用这个）

```powershell
# 本地
cd D:\project\buildcloud\yudao-ui\yudao-ui-admin-vue3
pnpm build:prod
scp -r dist ubuntu@43.139.148.109:~/buildcloud/frontend-dist
```

**Nginx 配置** `/etc/nginx/sites-available/buildcloud`：

```nginx
server {
    listen 80;
    server_name _;

    root /home/ubuntu/buildcloud/frontend-dist;
    index index.html;

    # 前端路由：history 模式需要 fallback 到 index.html
    # 否则刷新 /system/user 会 404
    location / {
        try_files $uri $uri/ /index.html;
    }

    # API 反向代理到网关
    location /admin-api/ {
        proxy_pass http://127.0.0.1:48080/admin-api/;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;

        # 文件上传需要
        client_max_body_size 50m;

        # 长连接（SSE / WebSocket）
        proxy_read_timeout 300s;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";
    }

    # 静态资源缓存
    location ~* \.(js|css|png|jpg|jpeg|gif|ico|svg|woff2?)$ {
        expires 30d;
        add_header Cache-Control "public, immutable";
    }
}
```

```bash
sudo ln -s /etc/nginx/sites-available/buildcloud /etc/nginx/sites-enabled/
sudo rm -f /etc/nginx/sites-enabled/default
sudo nginx -t && sudo systemctl reload nginx
```

### 3.10 开放防火墙

**腾讯云控制台** → 轻量应用服务器 → 防火墙：

| 端口 | 协议 | 用途 |
| --- | --- | --- |
| 22 | TCP | SSH |
| **80** | TCP | 前端 + API |

**不要开放** 13306 / 16379 / 8848 —— 数据库和管理端口暴露公网会被扫描攻击。

---

## 4. 日常更新（最常用）

### 4.1 只改了 Java 业务代码（最常见）

```bash
ssh ubuntu@43.139.148.109
cd ~/buildcloud

# 1. 拉取代码（只传 diff，几十 KB）
git pull origin main

# 2. 编译改动的模块（不用全量编译）
mvn -B -ntp -DskipTests -pl buildcloud-module-material/buildcloud-module-material-server \
    -am package

# 3. 重启对应服务
pkill -f "buildcloud-module-material"
sleep 3
source docker/.env
nohup java -Xms256m -Xmx384m -XX:+UseG1GC \
  -jar buildcloud-module-material/buildcloud-module-material-server/target/*.jar \
  --spring.profiles.active=local > logs/material.out.log 2>&1 &

# 4. 验证
sleep 40
curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1:48085/admin-api/system/auth/login
```

**耗时**：约 3-5 分钟（git pull 几秒 + 编译 2-3 分钟 + 启动 40 秒）

**`-pl ... -am` 是什么意思**：
- `-pl`：只编译这个模块
- `-am`：同时编译它依赖的模块（如 yudao-framework）
- **不加 `-am` 会报错**：找不到本地依赖

### 4.2 只改了前端

```bash
cd ~/buildcloud
git pull
cd yudao-ui/yudao-ui-admin-vue3
pnpm build:prod
# Nginx 直接指向 dist，无需 reload
```

**耗时**：约 2-3 分钟

### 4.3 改了配置/SQL

```bash
cd ~/buildcloud
git pull

# SQL 变更
docker exec -i -e MYSQL_PWD=$MYSQL_ROOT_PASSWORD bc-mysql \
  mysql -uroot ruoyi-vue-pro < sql/buildcloud/21-xxx.sql

# 配置变更（application.yaml）
# 需要重启所有受影响的服务
```

### 4.4 更新命令速查表

| 改动类型 | 命令 | 耗时 |
| --- | --- | --- |
| Java 代码 | `git pull` + `mvn -pl <module> -am package` + 重启 | 3-5 min |
| 前端代码 | `git pull` + `pnpm build:prod` | 2-3 min |
| SQL | `git pull` + `mysql < xxx.sql` | 10 s |
| 加新依赖（pom.xml） | 全量 `mvn clean package` | 10-12 min |
| 回滚到上个版本 | `git reset --hard HEAD~1` + 重新编译 | 5 min |

---

## 5. 压测

### 5.1 **必须分离压测机（这是关键）**

**本地压测的教训**（见 `docs/testing/perf-bottleneck-analysis.md`）：

```
压测客户端与服务同机 → 客户端抢 CPU → 并发利用率只有 1.3%
单请求 136ms，100 并发却要 10560ms（放大 77 倍）
```

**正确做法**：

| 角色 | 机器 | 说明 |
| --- | --- | --- |
| **服务端** | 云服务器 43.139.148.109 | 只跑业务，不跑压测 |
| **压测机** | **本地 Windows** | 不跑任何服务，只发请求 |

**这样压测机有完整 4核/16G 可用，不与服务端争抢。**

### 5.2 压测前准备

```bash
# 服务器上：重置压测数据
cd ~/buildcloud
source docker/.env

docker exec -e MYSQL_PWD=$MYSQL_ROOT_PASSWORD bc-mysql mysql -uroot ruoyi-vue-pro -e "
  DELETE FROM bc_requisition_item WHERE requisition_id IN (SELECT id FROM bc_requisition WHERE project_id=8001);
  DELETE FROM bc_requisition WHERE project_id=8001;
  DELETE FROM bc_stock_log WHERE project_id=8001;
  UPDATE bc_material_stock SET available_qty=1000000, locked_qty=0 WHERE project_id=8001;
"

docker exec bc-redis redis-cli -a $REDIS_PASSWORD --no-auth-warning DEL "pm:stock:8001:8001" "pm:prededuct:8001:8001"
docker exec bc-redis redis-cli -a $REDIS_PASSWORD --no-auth-warning SET "pm:stock:8001:8001" 1000000
```

### 5.3 本地执行压测

```powershell
# 本地 Windows（不启动任何服务）
cd D:\project\buildcloud

# 1. 编译压测器
$env:JAVA_HOME='D:\project\tools\jdk-17.0.21.1+2'
& "$env:JAVA_HOME\bin\javac.exe" -encoding UTF-8 -d "$env:TEMP\bcperf" scripts\perf\PerfRunner.java

# 2. 登录拿 token（从公网）
$login = curl.exe -s -X POST "http://43.139.148.109/admin-api/system/auth/login" `
  -H "tenant-id: 1" -H "Content-Type: application/json" `
  --data '{"username":"admin","password":"admin123"}' | ConvertFrom-Json
$token = $login.data.accessToken

# 3. 备单（准备足够的申领单用于提交压测）
# ...（见 scripts/perf/measure-submit-timing.ps1 的备单逻辑）

# 4. 压测
& "$env:JAVA_HOME\bin\java.exe" -cp "$env:TEMP\bcperf" com.buildcloud.perf.PerfRunner `
  --url http://43.139.148.109/admin-api `
  --token $token --ids "$env:TEMP\bc-ids.txt" `
  --concurrency 100 --seconds 20 --label "云端-V1"
```

### 5.4 压测时必须监控服务端

**另一个终端**（SSH 到服务器）：

```bash
# CPU / 内存 / 负载
watch -n 2 'echo "=== CPU ==="; top -bn1 | head -5; echo "=== 内存 ==="; free -h; echo "=== load ==="; uptime'

# 或者只看关键指标
while true; do
  clear
  echo "时间: $(date +%H:%M:%S)"
  echo "Load: $(cat /proc/loadavg | cut -d' ' -f1-3)"
  free -h | grep Mem
  docker stats --no-stream --format "table {{.Name}}\t{{.CPUPerc}}\t{{.MemUsage}}" | head -5
  sleep 2
done
```

**为什么要监控**：QPS 上不去时，要判断是「服务端 CPU 满」还是「压测机发不出请求」。

### 5.5 压测记录模板

每次都记录这几个数（否则数据没意义）：

| 项 | 值 |
| --- | --- |
| 时间 | |
| 并发数 | |
| QPS | |
| P50 / P95 / P99 | |
| 服务端 CPU | |
| 服务端内存 | |
| 压测机 CPU | |
| 结论 | |

---

## 6. 故障排查

### 6.1 服务起不来

```bash
# 1. 看日志
tail -100 logs/xxx.out.log

# 2. 常见错误对照表
grep -E "ERROR|Exception|Caused by" logs/xxx.out.log | head -20
```

| 错误关键字 | 原因 | 解法 |
| --- | --- | --- |
| `Access denied for user` | 环境变量没注入 | `source docker/.env` 后重启 |
| `Connection refused` | 中间件没起 | `docker compose ps` 检查 |
| `Port already in use` | 端口占用 | `lsof -i:48085` 找进程并 kill |
| `OutOfMemoryError` | 堆太小 | 调大 `-Xmx` 或减少服务数 |
| `No Such Service` | Nacos 里没这个服务 | 检查该服务是否启动成功 |

### 6.2 内存不够（最常遇到）

```bash
# 看谁在吃内存
docker stats --no-stream
ps aux --sort=-%mem | head -10

# 应急：停掉不用的服务
pkill -f "buildcloud-module-ai"     # 停 AI（最吃内存）
pkill -f "yudao-module-bpm"         # 停工作流

# 看 OOM 记录
dmesg | grep -i "out of memory"
journalctl -k | grep -i "killed process"
```

**长期方案**（三选一）：
1. 升级到 16GB
2. 分批启动（演示哪部分就起哪部分）
3. 调小 JVM 堆到 256M

### 6.3 前端能打开但接口 404

```bash
# 1. 检查网关是否在跑
curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1:48080/admin-api/system/auth/login

# 2. 检查 Nginx 反代配置
sudo nginx -t
sudo tail -50 /var/log/nginx/error.log

# 3. 检查服务是否注册到 Nacos
curl -s "http://127.0.0.1:8848/nacos/v1/ns/service/list?pageNo=1&pageSize=20" | python3 -m json.tool
```

### 6.4 磁盘满

```bash
# 找出大文件
du -h --max-depth=1 / | sort -rh | head -10
du -h --max-depth=1 ~ | sort -rh | head -10

# 常见元凶
docker system prune -a --volumes   # 清理未使用的镜像（慎用，会删数据卷）
find ~/buildcloud -name "*.jar" -size +100M   # 打包产物
journalctl --vacuum-time=7d        # 清理系统日志
```

---

## 7. 版本管理与回滚

### 7.1 版本即 git commit

```bash
# 查看当前部署的版本
cd ~/buildcloud
git log --oneline -1

# 记录到部署日志
echo "$(date '+%Y-%m-%d %H:%M') deployed $(git rev-parse --short HEAD)" >> deploy-history.log
```

### 7.2 回滚

```bash
cd ~/buildcloud

# 1. 回到上一个版本
git reset --hard HEAD~1
# 或指定版本
git reset --hard <commit-hash>

# 2. 重新编译并重启
mvn -B -ntp -DskipTests -pl <module> -am package
# 按 §4.1 重启服务
```

### 7.3 数据库回滚

**SQL 变更必须能回滚**。约定：

- 每个 SQL 文件必须写 `-- ROLLBACK:` 段（或说明为何不可回滚）
- 上线前先备份：`mysqldump ... > backup-$(date +%Y%m%d).sql`

```bash
# 备份
docker exec -e MYSQL_PWD=$MYSQL_ROOT_PASSWORD bc-mysql \
  mysqldump -uroot ruoyi-vue-pro > ~/backup-$(date +%Y%m%d-%H%M).sql
```

---

## 8. 目录结构

```
~/buildcloud/
├── docker/
│   ├── .env                  # 环境变量（不进仓库，必须手动创建）
│   ├── .env.template         # 模板
│   └── middleware.yaml       # 中间件编排
├── sql/
│   ├── mysql/ruoyi-vue-pro.sql   # 基座表
│   └── buildcloud/               # 业务表（按序导入）
├── buildcloud-module-*/      # 自研模块
├── yudao-*/                  # 基座模块
├── yudao-ui/yudao-ui-admin-vue3/
│   └── dist/                 # 前端构建产物
├── logs/                     # 服务日志
├── scripts/
│   ├── start-all.sh          # 启动全部服务
│   └── check-health.sh       # 健康检查
└── deploy-history.log        # 部署记录
```

---

## 9. 上线检查清单

**首次部署**：

- [ ] Swap 4GB 已创建（`free -h` 可见）
- [ ] Docker 已安装且镜像加速生效
- [ ] JDK 17 + Maven 已安装
- [ ] `docker/.env` 已创建（密码强度够）
- [ ] 8 个中间件全部 healthy
- [ ] 数据库表已导入（菜单 275 条）
- [ ] 后端已编译（8 个 jar 存在）
- [ ] `start-all.sh` 已配置 384M 堆
- [ ] 8 个服务全部启动成功
- [ ] 健康检查全绿
- [ ] 前端已构建并配置 Nginx
- [ ] 防火墙只开 22/80
- [ ] 公网可访问 `http://<公网IP>/`
- [ ] 能登录（admin/admin123）
- [ ] 菜单 8 个，各页面能打开

**每次更新**：

- [ ] 已备份数据库（改动 SQL 时）
- [ ] 记录了当前 commit
- [ ] 编译无错
- [ ] 服务重启后健康检查通过
- [ ] 更新 `deploy-history.log`

---

## 10. 已知问题与遗留

| 问题 | 状态 | 说明 |
| --- | --- | --- |
| 8GB 跑全栈很紧 | ⚠️ | 必须调 384M 堆 + 4GB swap |
| AI 服务吃内存 | ⚠️ | 演示时可临时停掉 |
| MinerU 需 GPU | ❌ | 云端 PDF 解析降级为 Tika/PDFBox |
| 压测必须分离客户端 | ⚠️ | 本地压测机 → 云服务端 |
| 未配置 HTTPS | ⚠️ | 需要域名 + 证书 |

---

## 11. 版本记录

| 版本 | 日期 | 变更 |
| --- | --- | --- |
| v1.0 | 2026-12-03 | 首版：完整部署流程（初始化/首次部署/日常更新/压测/排查/回滚） |
