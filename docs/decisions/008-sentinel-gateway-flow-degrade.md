# ADR-008: 引入 Sentinel 实现网关限流与服务熔断降级（规则存 Nacos）

- 日期：2026-12-04
- 状态：接受
- 关联：AGENTS R-4（重量级依赖须 ADR）/ §6.4（依赖保守）；spec v1.2 §3.1、§3.3、§6.1、D4、D23；lessons L2-19（基座未内置 Sentinel，生产仍应上）；`docs/plans/plan-sp-resilience.md`
- 补充经验：2026-12-04 Phase 0 实测——① SCA 2025.0.0.0 的 `sentinel.version=1.8.9`，四个坐标全被 BOM 托管；② 网关适配 jar 类名为 `SentinelGatewayFilter`/`SentinelGatewayBlockExceptionHandler`（包 `adapter.gateway.sc.*`），`BlockRequestHandler` 签名与旧版一致；③ webmvc `v6x` 适配器已用 **jakarta** 命名空间（Spring 6 兼容）；④ **阿里云镜像下 Sentinel 坐标 404，必须走 Maven Central**（`~/.m2` 只有 SCA 2021.0.4.0 旧缓存，首次构建需联网）

## 背景

spec 原文两处要求 Sentinel：

| 出处 | 原文 |
| --- | --- |
| §3.1 架构图 | `yudao-gateway │ 路由 / 鉴权 / Sentinel 限流` |
| §6.1 步骤① | `网关 Sentinel 限流（接口级 + 热点参数 materialId）` |
| D4 | 高并发深度全套，明确含 Sentinel |

但 W1 读码与 W5-P5 实证（lessons L2-19）确认：**基座（yudao-cloud master-jdk17）全仓 pom 无任何 `sentinel` 坐标**。W5 按「不新增依赖」用基座 `@RateLimiter` + 自研 `HotspotRateLimiter` 做了只覆盖「限流」的等价实现，并如实记录差异：

> Sentinel 特有的**熔断降级、规则可视化配置、Nacos 规则持久化、簇点链路监控**当前没有；生产环境仍应上 Sentinel。

spec §170 与 D23 同时写明「网关未内置 Sentinel，**W5 需要时引入并记 ADR**」「自研增强（网关限流）须记 ADR」。

因此：**引入 Sentinel 属于 spec 已授权的范围内动作**，本 ADR 履行 R-4 的记录与影响面说明义务。

现状缺口（本 ADR 要解决的）：

1. **网关层完全没有限流** —— 所有请求直接进业务服务，登录接口可被暴力刷；
2. **无熔断降级** —— 下游慢/挂时请求全部堆积，故障放大（缓存层已有降级，但 RPC/DB 层没有）；
3. **阈值写死在注解与 yaml**，改一次要重新部署（`@RateLimiter(time=1,count=50)` 是编译期常量）。

## 决策

### 1. 选型：Sentinel（方案 A），不选 Resilience4j 或混合方案

| 方案 | 结论 | 理由 |
| --- | --- | --- |
| **A. Sentinel（采纳）** | ✅ | 与 spec 原文一致；一次引入同时拿到限流 + 熔断 + 热点参数 + 规则热更新；面试口径清晰（"spec 计划的 Sentinel 已落地"） |
| B. Resilience4j | ❌ | 网关层限流要自己写（Gateway 的 `RequestRateLimiter` 是 Redis 实现，与 R4j 不通用），且与 spec 口径不符 |
| C. 混合（网关原生 + R4j） | ❌ | 两套规则模型，运维与讲解成本高 |

### 2. 版本由 BOM 托管

`yudao-dependencies` 已托管 `spring-cloud-alibaba.version = 2025.0.0.0`，Sentinel 坐标随该 BOM：

- `com.alibaba.cloud:spring-cloud-starter-alibaba-sentinel`
- `com.alibaba.cloud:spring-cloud-alibaba-sentinel-gateway`（网关适配）
- `com.alibaba.csp:sentinel-datasource-nacos`（规则持久化）

**不手写版本号**，避免与 BOM 漂移（参考 ADR-007 的依赖仲裁教训）。

### 3. 控制台不上云

8G 内存是硬约束（`docs/ops/middleware-limits.md`）。Sentinel Dashboard 单进程约 200-300MB，且当前部署已在 `start-services.sh` 中按分级堆紧排。

- 规则权威源 = **Nacos dataId**，由 `NacosDataSource` 拉取，客户端直连 Nacos 推送；
- 控制台**仅在需要可视化调试时本地起**，通过 `-Dcsp.sentinel.dashboard.server` 指向本地，规则仍写回 Nacos；
- 生产口径：规则变更走 Nacos 配置发布 + git 记录，不依赖控制台点按钮。

### 4. 网关与服务的接入方式不同（WebFlux vs Servlet）

| 位置 | 技术栈 | 接入方式 | 为什么 |
| --- | --- | --- | --- |
| `yudao-gateway` | Spring Cloud Gateway（WebFlux） | `SentinelGatewayFilter` + `GatewayFlowRule` + `ApiDefinition` + 自定义 `BlockRequestHandler` | **WebFlux 下 `@SentinelResource` 不生效**（响应式链路没有 AOP 切入点语义），必须走网关专用过滤器 |
| `buildcloud-module-*` | Spring MVC | `sentinel-spring-webmvc-v6x-adapter` + `@SentinelResource(fallback=...)` | 标准 Servlet 适配，`@Transactional` 等注解在同一代理体系内 |

### 5. 网关限流的响应必须统一为 `CommonResult`

默认 `BlockRequestHandler` 返回纯文本 `429 Too Many Requests`。本项目前端 axios 拦截器（`src/config/axios/service.ts`）**只认 `code` 字段**，纯文本会被当成网络异常并弹通用错误。因此必须自定义：

```json
{"code": 429, "data": null, "msg": "请求过于频繁，请稍后再试"}
```

### 6. 与现有三层限流的关系（**不替换，只补位**）

| 层 | 现有 | 本 ADR 后 |
| --- | --- | --- |
| 网关级 | ❌ 无 | ✅ Sentinel `GatewayFlowRule`（IP 维度 + 全局 QPS） |
| 接口级 | 基座 `@RateLimiter`（按调用方） | 保留，阈值改由 Nacos 驱动 |
| 热点参数级 | 自研 `HotspotRateLimiter`（Redis Lua，按 materialId） | 保留 —— Sentinel 热点参数规则需 `ParamFlowRule` + 入口埋点，在业务服务侧迁移成本高于收益；**两层等价能力，保留自研可讲清"为什么不用 Sentinel 的热点规则"** |
| 熔断层 | ❌ 无 | ✅ `DegradeRule`（慢调用比例 + 异常比例） |

### 7. 顺序：限流在前，熔断在后

请求进入后的判定顺序固定为：**网关限流 → 服务接口限流 → 熔断 → 业务**。理由：限流是「主动拒绝超量」，成本最低；熔断是「保护下游不被打穿」，代价是丢弃能正常服务的请求，应最后触发。

## 影响面

| 项 | 影响 |
| --- | --- |
| 启动耗时 | 每个服务 + Sentinel 客户端初始化（实测值待 Phase 0 记录） |
| 内存 | 客户端本身很小（几 MB），**不上控制台**是内存可控的关键前提 |
| 网关路由 | `GlobalFilter` 链增加 `SentinelGatewayFilter`（order 需排在鉴权过滤器之后） |
| 故障模式 | Sentinel 客户端连接 Nacos 失败时**降级为不限流**（fail-open），不放宽鉴权 |
| 回退 | 移除依赖 + 配置即可回退；规则在 Nacos 里，不留代码残留 |

## 验证（本 ADR 采纳后实测）

| 验证项 | 方法 | 结果 |
| --- | --- | --- |
| 依赖无冲突 | Maven Central 元数据 + BOM 源码逐项核对（2026-12-04 实测） | ✅ **全部被 `spring-cloud-alibaba-dependencies:2025.0.0.0` 托管**，`sentinel.version=1.8.9`：<br>① `spring-cloud-starter-alibaba-sentinel` ✅ 托管（Central latest=2025.1.0.0，含 2025.0.0.0）<br>② `spring-cloud-alibaba-sentinel-gateway` ✅ 托管（其 pom 传递 `sentinel-spring-cloud-gateway-v6x-adapter:1.8.9`）<br>③ `sentinel-datasource-nacos` ✅ 1.8.9 存在<br>④ `sentinel-spring-webmvc-v6x-adapter` ✅ BOM 显式管理 `${sentinel.version}` |
| 网关可启动（适配类核对） | 下载 `sentinel-spring-cloud-gateway-v6x-adapter:1.8.9` jar 用 javap 反编译核对 | ✅ **`SentinelGatewayFilter` 实现了 Spring Cloud Gateway 的 `GlobalFilter`/`GatewayFilter`/`Ordered`**；`BlockRequestHandler.handleRequest(ServerWebExchange, Throwable) → Mono<ServerResponse>` 签名未变。**坑（补充）**：包名是 `adapter.gateway.sc.*`（v6x jar 内），类名与旧版一致但导入路径要写对 |
| 服务侧 Spring 6 兼容 | 下载 `sentinel-spring-webmvc-v6x-adapter:1.8.9` jar 核对字节码常量池 | ✅ `BlockExceptionHandler.handle(jakarta.servlet.…, BlockException)` —— **jakarta 命名空间，适配 Spring 6 / Boot 3.5**；`@SentinelResource` 需另引 `sentinel-annotation-aspectj:1.8.9`（已确认存在） |
| 限流生效 / 规则热更新 | 需要真实服务与 Nacos | ⏳ 待 Phase 1/4 实测（依赖与类已就绪，可行性已确认） |

**回退触发条件**：以上前两项均通过，**方案 C 不触发**。仅当 Phase 1 实际运行时出现运行期不兼容（如 Gateway 自动配置在 Spring Cloud 2025.0.3 下不生效）才回退；届时网关层改用原生 `RequestRateLimiter`（Redis 令牌桶），服务层可保留 Sentinel 或换 Resilience4j。

**本地仓库注意**：`~/.m2` 当前只缓存了 SCA BOM `2021.0.4.0`，`2025.0.0.0` 全系构件**不在本地缓存**，Phase 1 首次构建必须联网（已验证 Maven Central 与阿里云镜像可达，阿里云镜像下这些坐标路径为 404，**必须走 Central**——这与项目默认 mirror 配置可能冲突，Phase 1 要先确认）。
