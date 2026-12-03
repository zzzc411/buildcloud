# 云端开发与运维指南（cloud-devops-guide）

| 项 | 内容 |
| --- | --- |
| 版本 | v1.0（2026-12-03） |
| 服务器 | 腾讯云轻量 4核8G / Ubuntu 22.04 / `<cloud-host>` |
| 适用 | 日常开发、服务开关、内存调优、安全加固 |

---

## 1. 服务清单与定位

### 1.1 八个服务的作用

| # | 服务 | 端口 | 定位 | 作用 | 必需性 |
| --- | --- | --- | --- | --- | --- |
| 1 | **gateway** | 48080 | **唯一入口** | 路由转发、鉴权、限流、跨域。所有请求都从这里进 | ⭐ **必需** |
| 2 | **system** | 48081 | **基座核心** | 用户/角色/菜单/部门/字典/租户。**所有服务依赖它做权限校验** | ⭐ **必需** |
| 3 | infra | 48082 | 基座支撑 | 文件上传(MinIO)、API 日志、定时任务、配置管理 | 可选 |
| 4 | bpm | 48083 | 基座支撑 | Flowable 工作流：流程定义、任务审批 | 需要审批流时必需 |
| 5 | **project** | 48084 | **自研业务** | 项目台账、合同、里程碑、成员、付款计划 | ⭐ **核心** |
| 6 | **material** | 48085 | **自研核心** | 物料/库存/**申领（性能主战场）**/供应商/对账 | ⭐⭐ **最重要** |
| 7 | report | 48086 | 自研业务 | 异步报表导出、汇总看板 | 可选 |
| 8 | ai | 48087 | 自研业务 | RAG 问答、知识库、PDF 解析 | 未部署（内存） |

### 1.2 依赖关系

```
公网 → Nginx(80)
         ↓
      gateway(48080)          ← 唯一对外
         ↓ Nacos 服务发现
    ┌────┴────┬─────────┐
    ↓         ↓         ↓
 system    自研四域   基座支撑
 (48081)  (48084-87) (48082-83)
    ↑
  所有服务都调它做权限校验（@PreAuthorize）
```

**重要**：`system` 不能停。停掉它，其他服务的鉴权会全部失败。

### 1.3 中间件（8 个独立 Docker 容器）

| 容器 | 镜像 | 映射端口 | 用途 |
| --- | --- | --- | --- |
| bc-mysql | mysql:8.4 | `127.0.0.1:13306` | 业务主库 |
| bc-redis | redis:7.4-alpine | `127.0.0.1:16379` | 缓存 + Lua 原子预扣 |
| bc-nacos | nacos-server:v3.0.3 | `127.0.0.1:8848` | 注册中心 + 配置中心 |
| bc-rmq-namesrv | buildcloud-rocketmq:5.3.1 | `127.0.0.1:9876` | MQ 名称服务 |
| bc-rmq-broker | buildcloud-rocketmq:5.3.1 | `127.0.0.1:10911` | MQ 消息代理 |
| bc-seata | seata-server:2.5.0 | `127.0.0.1:8091` | 分布式事务协调器 |
| bc-postgres | pgvector:0.8.7-pg17 | `127.0.0.1:5432` | 向量库（RAG） |
| bc-minio | bitnamilegacy/minio | `127.0.0.1:9000-9001` | 对象存储（文件） |

> **注意**：它们**不是"一个 Docker"**，而是 8 个独立容器，由 `docker/middleware.yaml` 编排。

**关键安全设计**：所有中间件端口都映射到 `127.0.0.1`，**公网无法访问**。即使云防火墙配错，数据库也不会暴露。

---

## 2. JVM 调优

### 2.1 核心公式（理解内存的第一步）

```
JVM 实际内存 = 堆(-Xmx) + 元空间(Metaspace) + 线程栈 + 直接内存 + CodeCache
             ≈ -Xmx × 1.3 ~ 1.8
```

**实测数据**（优化前）：

| 服务 | -Xmx | 实际 RSS | 放大比 |
| --- | --- | --- | --- |
| nacos | 512m | 736 MB | 1.44x |
| system | 384m | 566 MB | 1.47x |
| gateway | 384m | 430 MB | 1.12x |
| project | 384m | 543 MB | 1.41x |
| **material** | 384m | **691 MB** | **1.80x** |

**这就是 8 个服务撑爆 8GB 的原因**：设 384m 堆，实际要 500-700MB。

### 2.2 各内存区域与调优

| 区域 | 默认 | 说明 | 调优参数 |
| --- | --- | --- | --- |
| **堆** | 由 -Xmx 决定 | 对象实例 | 按业务调 |
| **Metaspace** | **无上限** | 类元数据，Spring 约 120-180MB | `-XX:MaxMetaspaceSize=192m` |
| **线程栈** | 1 MB/线程 | Tomcat 200 线程 = 200MB | `-Xss512k` |
| **直接内存** | = 堆大小 | Netty/NIO 缓冲 | `-XX:MaxDirectMemorySize=128m` |
| **CodeCache** | 240 MB | JIT 编译产物 | 默认够用 |

### 2.3 优化后的参数（**现行配置**）

```bash
-XX:+UseG1GC                          # G1：低延迟
-XX:MaxGCPauseMillis=200              # 目标停顿 200ms
-XX:MetaspaceSize=96m
-XX:MaxMetaspaceSize=192m             # ⭐ 封顶元空间
-Xss512k                              # ⭐ 线程栈减半
-XX:MaxDirectMemorySize=128m          # ⭐ 直接内存封顶
-XX:+UseStringDeduplication           # 字符串去重
-XX:+HeapDumpOnOutOfMemoryError      # OOM 转储
-Dfile.encoding=UTF-8
-Duser.timezone=Asia/Shanghai
```

### 2.4 分级堆大小（不同服务不同需求）

| 服务 | -Xmx | 理由 |
| --- | --- | --- |
| **material** | **448m** | 核心业务，缓存多 |
| system | 384m | 权限缓存、菜单树 |
| project | 384m | 业务查询多 |
| **gateway** | **256m** | 只做转发，不需要大堆 |

### 2.5 优化效果（实测）

| 指标 | 优化前 | 优化后 |
| --- | --- | --- |
| 可用内存 | **582 MB** | **2304 MB** |
| gateway RSS | 430 MB | 392 MB |
| project RSS | 543 MB | 528 MB |
| material RSS | 691 MB | 605 MB |

### 2.6 如何验证调优效果

```bash
# 1. 看堆的真实使用（不是 -Xmx）
jcmd <pid> GC.heap_info

# 2. 看 GC 频次（YGC 太频繁 = 堆太小）
jstat -gcutil <pid> 1000 5

# 3. 触发一次 GC 释放内存
jcmd <pid> GC.run

# 4. 看各内存区域明细（需加 -XX:NativeMemoryTracking=summary）
jcmd <pid> VM.native_memory summary
```

---

## 3. 服务开关

> 服务清单（模块路径 / 端口 / 堆 / 探活路径）唯一来源：`scripts/services.conf`。
> 下面的脚本都读它，**不要在文档或终端里手抄端口**。

### 3.1 单个服务

```bash
cd ~/buildcloud

# 启动（已在跑会跳过）
bash scripts/start-services.sh material

# 只看状态（8 个服务 × 端口）
bash scripts/start-services.sh --status

# 停止：按 jar 名精确匹配，不要用模块前缀模糊匹配
PID=$(pgrep -f buildcloud-module-material-server.jar) && kill $PID
```

### 3.2 全部服务

```bash
# 启动全部（按依赖顺序：system → infra → bpm → gateway → 自研）
bash scripts/start-services.sh all

# 全量重启（先停后起）
bash scripts/start-services.sh --restart

# 停止全部
bash scripts/start-services.sh --stop
```

不要用 `pkill -f "yudao-module|buildcloud-module|yudao-gateway"` 这种模糊匹配：基座的 `yudao-module-material` 等是**依赖库**，一旦被误杀会连带停机。

### 3.3 中间件（Docker）

```bash
cd ~/buildcloud

# 全部
docker compose -f docker/middleware.yaml up -d
docker compose -f docker/middleware.yaml down

# 单个
docker stop bc-mysql && docker start bc-mysql
docker restart bc-redis

# 只看状态
docker ps --format "table {{.Names}}\t{{.Status}}"
```

### 3.4 推荐组合（按场景选）

| 场景 | 启动哪些 | 内存占用 |
| --- | --- | --- |
| **只演示核心** | system + gateway + project + material | ~2.1 GB |
| **完整演示** | 上面 + infra + bpm + report | ~3.5 GB |
| **全功能** | 全部 8 个 | ~4.5 GB（紧张） |
| **压测** | system + gateway + material | ~1.7 GB |

---

## 4. 公网暴露与安全

### 4.1 优化后的监听状态

| 端口 | 监听 | 公网可达 | 说明 |
| --- | --- | --- | --- |
| 22 | 0.0.0.0 | 是 | SSH（云防火墙限制来源 IP 更安全） |
| **80** | 0.0.0.0 | ✅ **是** | Nginx（前端 + API 入口） |
| **48080** | 0.0.0.0 | ⚠️ 是 | gateway（云防火墙默认拦截） |
| 48081 | `127.0.0.1` | ❌ **否** | system |
| 48084 | `127.0.0.1` | ❌ **否** | project |
| 48085 | `127.0.0.1` | ❌ **否** | material |
| 13306/16379/8848/5432/9000/9876/8091 | `127.0.0.1` | ❌ **否** | 所有中间件 |

### 4.2 ⚠️ 安全加固的**错误做法与正确做法**

#### 错误做法（我踩过，导致服务间调用全部失败）

```bash
# ❌ 不要这样做
java -jar xxx-server.jar --server.address=127.0.0.1
```

**后果**：
```
服务实际监听：127.0.0.1:48082（只有本机）
Nacos 注册地址：<服务器内网IP>:48082（内网 IP，因为 Spring Cloud 取的是网卡 IP）
                ↓
其他服务从 Nacos 拿到 <服务器内网IP>:48082 去连
                ↓
Connection refused（因为 48082 只监听了 127.0.0.1）
```

**排查过程**：
```bash
# 症状：登录返回 500，日志显示
feign.FeignException$ServiceUnavailable: Load balancer does not contain an instance for the service infra-server
java.net.ConnectException: Connection refused

# 定位：
curl -s "http://127.0.0.1:8848/nacos/v1/ns/instance/list?serviceName=infra-server" | grep '"ip"'
# → "ip":"<服务器内网IP>"    ← 注册的是内网 IP

ss -tln | grep 48082
# → LISTEN [::ffff:127.0.0.1]:48082    ← 实际只监听回环
# 两者不匹配 → 必然连不上
```

#### 正确做法：绑定 0.0.0.0 + 云防火墙限制

```bash
# ✅ 什么都不加（默认 0.0.0.0），让 Nacos 注册和监听保持一致
java -jar xxx-server.jar --spring.profiles.active=local
```

**安全边界放在云防火墙**（腾讯云控制台 → 轻量应用服务器 → 防火墙）：

| 端口 | 开放 | 说明 |
| --- | --- | --- |
| 22 | ✅ | SSH |
| 80 | ✅ | Nginx（前端 + API） |
| 48080~48087 | ❌ **不开放** | 云防火墙直接拦截，公网访问不到 |

**效果**：
- 服务间调用正常（都绑 0.0.0.0，内网互通）
- 公网只能通过 Nginx(80) → gateway 访问
- 其他服务端口即使监听 0.0.0.0，也被云防火墙挡住

#### 验证命令

```bash
# 确认服务绑定 0.0.0.0（这是对的）
ss -tln | grep 48082
# → LISTEN *:48082    ✅

# 确认公网访问不到（从本地测）
curl -m 3 http://<cloud-host>:48082/
# → 超时（云防火墙拦截）    ✅
```

### 4.3 验证命令

```bash
# 应只有 80 和 48080 是 0.0.0.0 或 *
ss -tln | grep -E ":(80|4808[0-9]) "
```

### 4.4 云防火墙（控制台设置）

**腾讯云控制台 → 轻量应用服务器 → 防火墙**：

| 端口 | 协议 | 来源 | 保持开放 |
| --- | --- | --- | --- |
| 22 | TCP | 全部 | 是（建议限自己 IP） |
| 80 | TCP | 全部 | 是 |
| 48080 | TCP | 全部 | **可关闭**（Nginx 已代理，无需直连） |

---

## 5. 在云端开发（不用本地内存）

### 5.1 推荐方案：VS Code Remote SSH

**服务器零额外内存开销**。

**步骤**：

1. 本地 VS Code 安装插件 **Remote - SSH**
2. `Ctrl+Shift+P` → `Remote-SSH: Connect to Host`
3. 输入 `<user>@<cloud-host>`
4. 打开 `/home/ubuntu/buildcloud`

**效果**：文件直接在服务器上编辑，终端在服务器上执行，VS Code 本体只占本地约 500MB。

### 5.2 开发流程（改代码 → 上线）

> **云端禁止直接改源码文件**（AGENTS.md §5.1 铁律 1/4：云端只拉不推、禁止 scp 同步源码）。
> 改代码一律在本地 `D:\project\buildcloud` 完成、编译通过后 push；云端只执行部署脚本。

```bash
# 本地：编译 + 单测（R-5）通过后提交推送
git add <改动文件> && git commit -m "fix(material): ..." && git push origin main

# 云端：一条命令完成「拉码 → 编译 → 备份 jar → 重启 → 探活」
ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/dev-deploy.sh material"
```

`dev-deploy.sh` 内部做的事（不需要也不允许手工重放）：

| 步骤 | 说明 |
| --- | --- |
| 拉代码 | 工作区**有未提交改动则直接中止**（防止用非 commit 的代码编译）；紧急时显式加 `--no-pull` |
| 编译 | `mvn -pl <模块> -am package -DskipTests`，增量 2-3 分钟；**服务器上不跑单测**（R-5 在本地做） |
| 备份 | 现网 jar 复制为 `<jar>.prev`，供 `--rollback` 使用 |
| 重启 | 停进程 → 调 `start-services.sh <服务>`，JVM 参数与全量启动完全一致 |
| 探活 | 调 `check-health.sh <服务>`，**看响应体**：网关 code=0 / 服务 401·403 或含 code 的 JSON |

**回滚**：

```bash
ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/dev-deploy.sh material --rollback"
```

回滚是**产物级**的（jar 还原），服务器源码仍是 `main` 最新版；要彻底回退，先在本地 `git revert` 再正常部署一次。

> 常见误判：`curl http://127.0.0.1:48085/admin-api/system/auth/login` 这类「拿网关路径打业务服务」的探针**恒 404**，不能当作服务健康判据。统一用 `check-health.sh`，它按 `scripts/services.conf` 里每个服务自己的路径探测。

### 5.3 备选：Code-Server（浏览器版 VS Code）

**能用但与 Remote SSH 相比多占 200-300MB 服务器内存。**

```bash
curl -fsSL https://code-server.dev/install.sh | sh

mkdir -p ~/.config/code-server
cat > ~/.config/code-server/config.yaml <<EOF
bind-addr: 127.0.0.1:8888
auth: password
password: <你的强密码>
cert: false
EOF

sudo systemctl enable --now code-server@ubuntu
```

**Nginx 加反代**（`/etc/nginx/sites-available/buildcloud`）：

```nginx
location /code/ {
    proxy_pass http://127.0.0.1:8888/;
    proxy_set_header Host $host;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_http_version 1.1;
}
```

浏览器打开 `http://<cloud-host>/code/`

### 5.4 方案对比

| 方案 | 服务器额外内存 | 本地内存 | 推荐度 |
| --- | --- | --- | --- |
| **VS Code Remote SSH** | **0** | ~500MB | ⭐⭐⭐ **首选** |
| Code-Server | 200-300MB | 0（只开浏览器） | ⭐⭐ 服务器内存充足时 |
| 本地开发 + 上传 | 0 | 4-6GB | ❌ 已不推荐 |

---

## 6. 版本更新（日常迭代）

### 6.1 更新速查表

> **唯一入口是脚本**（AGENTS.md §5.2）。下表是「哪个脚本 + 大概多久」，不要照着拼命令。

| 改动 | 脚本 | 耗时 |
| --- | --- | --- |
| **Java 代码** | `bash scripts/dev-deploy.sh <服务>` | 2-4 min |
| 前端代码 | `bash scripts/deploy-frontend.sh` | 1-2 min（构建 40-90 s + 回归） |
| SQL | `docker exec -i bc-mysql mysql ... < xxx.sql`（改表结构属 R-4，先问人） | 10 s |
| pom.xml 加依赖 / 新增模块 | `bash scripts/dev-deploy.sh all` | 10-12 min |
| 回滚后端 | `bash scripts/dev-deploy.sh <服务> --rollback` | 1 min |
| 回滚前端 | `bash scripts/deploy-frontend.sh --rollback` | 10 s |

### 6.2 从 GitHub 拉最新代码

拉取已内置在部署脚本里，**不需要单独 `git pull`**：

- `dev-deploy.sh`：工作区有未提交改动 → 中止（先把改动回流到本地提交）；干净且落后 → 自动拉取；
- `deploy-frontend.sh`：工作区有未提交改动 → 跳过拉取并用当前工作区构建（打印警告）；干净 → 自动拉取。

### 6.3 前端更新

前端**不再采用「本地构建 + scp 上传」**（AGENTS.md §5.1 铁律 4）。云端一条命令：

```bash
ssh <user>@<cloud-host> "bash ~/buildcloud/scripts/deploy-frontend.sh"
```

脚本完成：拉码 → 依赖检查 → `pnpm build:prod` → 产物自检 → 备份 `frontend-dist.bak` → 发布 → 四项回归，无需重启 Nginx。

---

## 7. 故障排查

### 7.1 服务起不来

```bash
cd ~/buildcloud
# 一次看全：谁没起、谁 5xx、失败服务日志摘要
bash scripts/check-health.sh

# 单独看日志
tail -100 logs/xxx.out.log
grep -E "ERROR|Caused by" logs/xxx.out.log | head -10
```

| 错误 | 原因 | 解法 |
| --- | --- | --- |
| `Access denied for user` | 环境变量没注入 | `source docker/.env` 后经脚本重启 |
| `Connection refused` | 中间件没起 | `docker ps` 检查 |
| `Port already in use` | 端口占用 | `bash scripts/start-services.sh --status`，再 `lsof -i:<port>` |
| `OutOfMemoryError` | 堆太小 | 改 `scripts/services.conf` 第 4 列后 `--restart` |
| 探活 404 | 探测路径过期 | 改 `scripts/services.conf` 第 5 列 |

### 7.2 内存不足

```bash
# 一次性快照：各服务 RSS vs Xmx、Docker、Swap、磁盘
bash ~/buildcloud/scripts/diag-server.sh

# 应急释放
bash ~/buildcloud/scripts/start-services.sh --stop   # 全停
jcmd <pid> GC.run                                    # 触发 GC
docker builder prune -f                              # 清构建缓存
```

停单个非核心服务请按 PID 精确停（`pgrep -f <jar 名>`），不要用模块前缀模糊匹配——基座的 `yudao-module-*` 是依赖库。

### 7.3 前端打不开

```bash
sudo nginx -t                          # 配置检查
sudo tail -50 /var/log/nginx/error.log
curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1/
bash ~/buildcloud/scripts/deploy-frontend.sh --rollback   # 回滚上一版产物
```

---

## 8. 当前状态快照（2026-12-03 09:52 实测）

| 项 | 值 |
| --- | --- |
| 运行服务 | **3 个**（gateway / system / material） |
| **未运行** | **project（48084）** —— 经 Nginx 访问 `/admin-api/buildcloud-project/**` 返回 `503 Unable to find instance for buildcloud-project-server` |
| 监听端口 | 80、48080、48081、48085 |
| 中间件 | 8/8 健康 |
| 可用内存 | **2444 MB** |
| 已用内存 | 4982 MB |
| Swap 使用 | 396 MB / 4095 MB |
| 磁盘 | 95 GB 可用 / 118 GB（17%） |

### 8.1 云端开发环境（2026-12-03 补齐）

| 项 | 版本 / 状态 |
| --- | --- |
| Node.js | v24.14.0（`/usr/local/lib/nodejs/node-v24.14.0-linux-x64`，软链至 `/usr/local/bin`） |
| npm | 11.9.0 |
| pnpm | 10.34.9（`npm i -g pnpm@10 --prefix /usr/local`） |
| JDK | 17.0.21.1 Temurin |
| Maven | 3.6.3（偏旧，建议升 3.9.x） |

### 8.2 代码纳管

`~/buildcloud` 已于 2026-12-03 纳入 git 管理（此前**非** git 仓库，改动无法追溯）：

| 项 | 值 |
| --- | --- |
| 基线提交 | `4e8c127 chore: 服务器代码纳管基线` |
| 纳入文件 | 3185 个（源码约 35 MB），`.git` 占 22 MB |
| 已排除 | `target/`(1.8G)、`logs/`(84M)、`frontend-dist/`(11M)、`docker/.env`、`**/application-local.yaml` |

> 云端改动后务必在本机 `git pull` 同步；仓库尚未配置远端（remote），如需跨机同步请补 `git remote add origin <url>`。

---

## 9. 版本记录

| 版本 | 日期 | 变更 |
| --- | --- | --- |
| v1.0 | 2026-12-03 | 首版：服务定位、JVM 调优（可用内存 582MB→2304MB）、安全加固（非 gateway 只监听本机）、云端开发方案对比 |
| v1.1 | 2026-12-03 | 实测校正：§5.2 删除自相矛盾的 `--server.address=127.0.0.1`；§8 快照改为实测 3 服务（project 未运行）；新增 §8.1 云端开发环境（Node 24.14.0 / pnpm 10.34.9）、§8.2 代码纳管记录 |
| v1.2 | 2026-12-04 | 与 AGENTS.md §5.2 对齐：§3 服务开关改为读 `scripts/services.conf`；§5.2 删除「云端直接改源码 + 手敲 mvn/nohup」旧流程，改为 `dev-deploy.sh`（含 jar 回滚）；§6 前端删除 scp 上传口径、统一 `deploy-frontend.sh`；§7 判据改为 `check-health.sh` 响应体判定；真实公网 IP 全部替换为 `<cloud-host>` 占位（R-1） |
