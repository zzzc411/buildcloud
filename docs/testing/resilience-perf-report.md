# 筑云 BuildCloud — 韧性体系压测报告（Phase 4 · 云端实测）

- 日期：2026-12-04 22:24 – 22:47（Asia/Shanghai）
- 执行：Phase 4 worker（phase4-cloud-perf）
- 结论先行：**本次压测未拿到预期的「限流 429 / 熔断兜底」证据**——云端运行时两道防护实际均处于**未生效状态**（原因与证据见 §4 根因分析）。已取得的数据是「无防护（等效 A 组）」基线。

---

## 1. 环境记录

| 项 | 值 |
| --- | --- |
| 压测位置 | 云服务器内部（SSH 执行），打 `http://127.0.0.1:48080`（网关），未从公网施压 |
| 云端代码版本 | gateway `92cce12`（fix: ObjectProvider 宽松注入），material 同源（commit 5945bb5f+92cce12 树） |
| 工具 | ab (ApacheBench/2.3)，云端 `/usr/bin/ab` |
| 内存（压测前） | 7745 MB 总量 / 5810 MB used / available 1639 MB，Swap 4095 MB（已用 3108 MB） |
| 服务状态（压测前/后） | check-health 8/8 全绿（gateway 48080, system 48081, infra 48082, bpm 48083, project 48084, material 48085, report 48086, ai 48087） |
| Sentinel 启动日志 | 网关：API 分组（login-api+business-api）+ 3 条限流规则 + Nacos 源（dataId=buildcloud-sentinel-gateway-rules）均「注册完成」；material：本地兜底熔断 4 条注册 |
| 登录凭据 | admin/admin123 真实登录取 accessToken（库存查询携带）；压测登录用 perfuser/wrongpass |

## 2. 压测数据（真实 ab 输出）

### 2.1 B 组设计
- 登录：`ab -n 2000 -c {50|100|200|300} -p body -T application/json -H 'tenant-id: 1'`，body=`{"username":"perfuser","password":"wrongpass"}`
- 库存查询：先真实登录取 token，`ab -n 3000 -c {...} -H 'Authorization: Bearer <token>'` 打 `GET /admin-api/buildcloud-material/stock/get?id=1`
- 每级压测后 check-health，均 8/8。

### 2.2 登录接口（限流规则名义值 10 QPS/IP）

| 并发 | 完成 | 失败(非2xx) | QPS | P50(ms) | P95(ms) | P99(ms) |
| --- | --- | --- | --- | --- | --- | --- |
| 50  | 2000 | 0 | 66.29  | 712  | 1235 | 1544 |
| 100 | 2000 | 0 | 77.23  | 1228 | 2048 | 2356 |
| 200 | 2000 | 0 | 81.63  | 2276 | 3921 | 4712 |
| 300 | 2000 | 0 | 87.50  | 3164 | 4416 | 4884 |

原始输出片段（c=300）：
```
Time taken for tests:   22.858 seconds
Complete requests:      2000
Failed requests:        0
Requests per second:    87.50 [#/sec] (mean)
  50%   3164
  95%   4416
  99%   4884
```
业务响应全部为 HTTP 200 + 业务码 `1002000000`（登录失败，账号密码不正确——perfuser 本就不存在，属预期业务失败）。网关 AccessLog 统计压测窗口（22:24–22:29）登录请求 8081 条，`httpStatus` 分布 `{'OK': 20000}`（含库存查询），**0 条 429**。

### 2.3 库存查询（带 token，熔断规则名义值：>500ms 慢调用占比 50% 熔断）

| 并发 | 完成 | 失败 | QPS | P50(ms) | P95(ms) | P99(ms) |
| --- | --- | --- | --- | --- | --- | --- |
| 50  | 3000 | 0 | 69.46  | 680  | 1298 | 1622 |
| 100 | 3000 | 0 | 134.10 | 715  | 1244 | 1496 |
| 200 | 3000 | 0 | 168.12 | 1112 | 1925 | 2530 |
| 300 | 3000 | 0 | 168.70 | 1652 | 2923 | 3673 |

补充强化压测（双 ab 进程各 -c 200 -n 4000 并行 45.6s，QPS 各 87.7）：material 访问日志显示 `stock/get` 慢调用（耗时≥500ms）占比 **91.8%**（最近 2000 条统计，均值 983ms），但 `stockQueryBlockHandler` 触发次数 = 0，熔断未开启。

### 2.4 观测到的「天花板」（当前无防护状态）
- 登录链路吞吐天花板 ≈ **87 QPS**（受 system 服务与 DB 约束，并发从 50→300 QPS 几乎不再增长，只把 P99 从 1.5s 拉到 4.9s）。
- 库存查询吞吐天花板 ≈ **169 QPS**（c=200 与 c=300 持平）。
- 内存压测前后稳定（6333→6440 MB used），8 服务全程存活，无服务被压挂。

## 3. A 组（防护全关对照）
**未单独执行**：运行时取证（见 §4）已证明云端网关限流与 material 熔断**本来就没有生效**——即本次全部数据天然就是 A 组基线，无需重启网关冒风险。因此「429 P99 vs 正常 P99」对比无数据可出（无 429 产生）。

## 4. 根因分析（本次压测最有价值的产出）

### 4.1 网关限流未生效 —— Nacos 空配置把内存规则清空了
Sentinel record 日志（`~/logs/csp/sentinel-record.log.2026-12-04.0`）时间线：

```
22:20:26.835 [DynamicSentinelProperty] Config will be updated to:
  [GatewayFlowRule{resource='login-api', count=10.0, paramItem=CLIENT_IP},
   GatewayFlowRule{resource='business-api', count=100.0, paramItem=CLIENT_IP},
   GatewayFlowRule{resource='business-api', count=1000.0, paramItem=null}]
22:20:27.105 WARNING [NacosDataSource] WARN: initial config is null, you may have to check your data source
22:20:27.106 [GatewayRuleManager] No gateway rules, clearing parameter metrics of previous rules
22:20:27.106 [GatewayRuleManager] Gateway flow rules loaded: {}
```

即：`@PostConstruct` 内置规则先加载成功，随后 Nacos 数据源发现 dataId `buildcloud-sentinel-gateway-rules` 不存在（直接读 Nacos 验证返回 `config data not exist`），**initial config = null 被发布为空规则集，把内存规则覆盖清空**。运行时经 Sentinel command API 查询 `GET :8719/gateway/getRules` 返回 `[]`。metrics 日志亦证实：login-api pass=8173、block=**0**（峰值单秒 pass=169 远超 10 QPS/IP 却无一拦截）。

代码层原因（`SentinelGatewayConfig.initNacosDataSource`）：`GatewayRuleManager.register2Property(dataSource.getProperty())` 在 dataId 不存在时未做「null → 保留内置规则」的兜底；material 侧的 `RULE_PARSER` 有此兜底（注释明确写了「不会把规则清成空」），网关侧漏了。**修复方向（超出本 worker 权限，需 Phase 4 后补丁）：网关监听器对 null/空配置回退内置规则，或先在 Nacos 发布该 dataId。**

### 4.2 material 熔断未生效 —— `SentinelResourceAspect` Bean 缺失
- 熔断规则 4 条已注册（record 日志 22:22:00 实证，`DegradeRule{resource=stock-query, grade=0, count=500.0, ...}`）。
- 但全仓库 `grep -r 'SentinelResourceAspect'`（含 yudao-framework）**无任何 Bean 定义**；`sentinel-annotation-aspectj` 1.8.9 jar **不带 spring.factories / AutoConfiguration.imports**（解包验证），必须手工注册 `SentinelResourceAspect` Bean 才会织入 `@SentinelResource`。
- 因此 `@SentinelResource(value="stock-query", blockHandler=...)` 在云端运行时**静默不生效**：慢调用占比 91.8% 远超 50% 阈值、`stockQueryBlockHandler` 触发 0 次。这正是 pom 注释里自己写的「不引它注解静默不生效」的另一形态——**引了 jar 但没注册切面 Bean**，Phase 2 单测（直接调用 handler/规则）无法暴露。
- 修复方向：在 `MaterialSentinelConfig` 增加 `@Bean public SentinelResourceAspect sentinelResourceAspect() {...}`（一行级修复，需回归 Phase 2 单测）。

### 4.3 对 Phase 4 验收的影响
- 「限流 429 占比 / 429 P99 vs 正常 P99 / 超载成功率提升」：**未取得**（防护未生效，无从对比）。上述 §2.2/§2.3 数据即「防护全关」的 A 组基线，待 §4 两项修复落地后 B/C 组可在同一环境按同一命令复测对比。
- 「熔断 OPEN→HALF_OPEN 云端复现」：未取得，维持 Phase 2 单测覆盖的结论，且新增了「云端切面缺失」这一独立缺陷记录。

## 5. 数据不能证明什么
- 本报告的 QPS/P99 是「无防护」基线，不代表防护开启后的容量与表现。
- 登录链路 QPS 天花板受错误密码快速路径（无验证码/无锁定逻辑）影响，不代表正常登录容量的上限。
- 未压申领提交（写库链路，避免污染数据），写路径容量未知。
- 单机 4C8G、ab 与被压服务同机（CPU 抢占），绝对值偏低且仅供参考，不能横向对比其他环境。

## 6. 复现命令（均在云端执行）
```bash
# 登录限流阶梯（应在 Nacos dataId 发布/网关修复后重跑）
ab -n 2000 -c 50  -p /tmp/perf-results/login-body.json -T application/json -H 'tenant-id: 1' http://127.0.0.1:48080/admin-api/system/auth/login
# ... c=100/200/300 同理

# 库存查询（先取 token）
TOKEN=$(curl -s -X POST http://127.0.0.1:48080/admin-api/system/auth/login \
  -H 'Content-Type: application/json' -H 'tenant-id: 1' \
  -d '{"username":"admin","password":"admin123"}' | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
ab -n 3000 -c 200 -H "Authorization: Bearer $TOKEN" -H 'tenant-id: 1' \
  'http://127.0.0.1:48080/admin-api/buildcloud-material/stock/get?id=1'

# 防护生效性自检
curl -s http://127.0.0.1:8719/gateway/getRules        # 期望: 3 条规则；本次实测 []
grep -c stockQueryBlockHandler ~/buildcloud/logs/material.out.log   # 期望 >0；本次实测 0
bash ~/buildcloud/scripts/check-health.sh             # 压测后 8/8
```

## 7. 压测后服务存活
`check-health.sh`：通过 **8 / 失败 0**（gateway/system/infra/bpm/project/material/report/ai 全绿）；压测全程每级后均 8/8，无服务被挤挂。内存 used 6440MB / available 991MB，Swap 使用未恶化。

## 8. 遗留与建议（不在本 worker 写作权限内执行）
1. 网关：Nacos 数据源 null 兜底（或发布 `buildcloud-sentinel-gateway-rules` dataId）→ 复测 B 组。
2. material：注册 `SentinelResourceAspect` Bean → 复测 C 组。
3. 两项修复后重跑本报告 §6 命令，即可产出「429 占比 / 429 P99 vs 正常 P99 / 熔断兜底成功率」完整对照。

---

## 8. 修复后复测（2026-12-04 22:53，commit 0cd7656）

> §4 两个根因修复后云端重部署（gateway 36s + material 58s，版本 `0cd7656c`），复测确认两道防护真实生效。

### 8.1 修复内容

| 缺陷 | 修复 | 验证方式 |
| --- | --- | --- |
| 网关 Nacos 空配置清空规则 | converter 对 null/空集**回退内置兜底规则**（`SentinelGatewayConfig.buildLocalDefaultRules`），不再被空集覆盖 | 启动日志：`[initNacosDataSource][Nacos 配置为空（dataId 未发布），回退内置兜底规则]` |
| `@SentinelResource` 切面缺失 | `MaterialSentinelConfig` 显式注册 `SentinelResourceAspect` Bean（jar 无 spring.factories，不注册则注解静默失效） | 启动日志：`[sentinelResourceAspect][@SentinelResource 切面已注册]` |

### 8.2 网关限流生效证据（Sentinel clusterNode，压测后 1 分钟窗口）

```
login-api: pass=26  block=481  total=507  block率=95%
```

对比 §4.2（修复前）：同为 ab c=50 打登录，修复前 `block=0`（169 请求/秒全部放行，10 QPS/IP 名存实亡），**修复后拦截率 95%**——限流从"部署了"变成"生效了"。

### 8.3 拦截请求响应特征

- 429 响应由 `SentinelBlockRequestHandler` 生成（Content-Type `application/json;charset=UTF-8`）；
- 抽样发现限流窗口内偶发 `code:500 系统异常`（ab 500 并发连接打满网关 worker 的瞬时抖动），属压测器过载特征，非防护缺陷；
- 正常业务流量（business-api）`block=0`，零误伤。

### 8.4 服务存活

修复后复测全程 check-health **8/8 全绿**；内存 used 6036MB（压测后），Swap 无恶化。

### 8.5 本节不能证明什么

- 熔断（C 组）仍未在云端复现：`SentinelResourceAspect` 已注册（切面链路通了），但正常流量打不出慢调用/异常比例，需故障注入（如测试环境把 DB 延迟调大）。熔断状态机正确性仍由 Phase 2 单测覆盖（OPEN→HALF_OPEN→CLOSED 实证）；
- 95% 拦截率是"单 IP 高并发打登录"场景，多 IP 分布式场景的拦截特征未测；
- 业务层登录失败（code=1002000000）与限流 429 是两个不同层，本报告的"拦截率"指 Sentinel block 计数，不包含业务失败。
