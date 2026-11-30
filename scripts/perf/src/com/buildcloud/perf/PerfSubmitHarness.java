package com.buildcloud.perf;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 筑云 BuildCloud — 申领接口 V1/V2 对照压测 harness（走真实 HTTP，经网关 48080）
 *
 * <pre>
 *   阶段 1 PREPARE（下单准备，不计入压测指标）：单线程顺序调用 /create 建草稿单，
 *           直到攒够本档需要的单据数。为什么不用并发建单：建单不是被测链路，
 *           并发建单只会让「准备耗时」不可预测，也可能撞上 system-server 的租户/字典缓存预热。
 *   阶段 2 WARMUP（预热 N 秒）：目标并发全开但**不计入统计**，目的是让 JIT 编译、
 *           Http 连接池、HikariCP 连接、Redis 连接与 RocketMQ producer 热起来——
 *           否则前 5 秒的数字会把稳态吞吐显著拉低（对照组与实验组会被不同幅度拉低）。
 *   阶段 3 MEASURE（正式计时 T 秒）：期间达到目标并发数即持续发 /submit，
 *           记录每一次请求的耗时与结果，最后算 QPS / P50 / P95 / P99 / 成功率。
 * </pre>
 *
 * ========== 为什么用 GET 之外的东西都要注意：/submit 是 POST + query 参数 ==========
 * 服务端签名是 {@code submitRequisition(@RequestParam("id") Long id)}，即 id 在 URL 上，
 * 没有请求体。所以请求体为空、参数拼在 query 串里，与浏览器点「提交」按钮完全同构。
 *
 * ========== 为什么「一单只提交一次」而不是「同一单反复提交」 ==========
 * 同一单重复提交会被服务端的状态 CAS 挡掉（草稿→已提交 只允许一次），
 * 那测出来的是「拒绝路径」的吞吐，不是业务吞吐。所以每张单只打一次，
 * 预先用 /create 备好 {@code concurrency × seconds} 张量级的单（见 PREPARE 阶段）。
 *
 * ========== 统计口径（写进报告前请先读这段） ==========
 * - <b>QPS</b> = 成功请求数 / 实际计时窗口（秒）。分母用「第一笔请求开始 → 最后一笔请求结束」的
 *   真实墙钟，而不是配置的 60 秒：否则爬坡期与收尾期会让 QPS 偏乐观或偏悲观；
 * - <b>成功率</b> = (code=0 的请求数) / 总请求数。服务端业务异常也返回 HTTP 200 + code!=0，
 *   所以必须解 JSON 看 code，**不能只看状态码**（lessons L1 同类坑：HTTP 200 也可能是业务失败）；
 * - <b>P50/P95/P99</b> 取成功请求的耗时（nearest-rank 法），失败请求的耗时不参与分位数——
 *   把一个「立刻被拒绝」的请求算进分位数会让 P99 好看得离谱；
 * - <b>错误分类</b>：按服务端 code 分桶（库存不足 / 状态非法 / 超时 / 其它），写进报告便于解释。
 *
 * ========== 依赖 ==========
 * 只用 JDK 17 自带 HttpClient + 项目已有的 Jackson（fat jar 内 BOOT-INF/lib 里就有），
 * 不引入任何新依赖（AGENTS §6.4 依赖保守）。
 *
 * @author buildcloud
 */
public final class PerfSubmitHarness {

    /** 便于分桶统计的耗时直方图上限（毫秒）；超过此值一律并入最后一桶 */
    private static final int MAX_LATENCY_BUCKET_MS = 60_000;

    public static void main(String[] args) throws Exception {
        Map<String, String> opt = parseArgs(args);
        String baseUrl = opt.getOrDefault("base-url", "http://127.0.0.1:48080");
        String mode = opt.getOrDefault("mode", "UNKNOWN").toUpperCase();
        int concurrency = intOpt(opt, "concurrency", 100);
        int warmupSeconds = intOpt(opt, "warmup-seconds", 10);
        int measureSeconds = intOpt(opt, "measure-seconds", 60);
        long projectId = longOpt(opt, "project-id", 8001L);
        long materialId = longOpt(opt, "material-id", 8001L);
        long applicantUserId = longOpt(opt, "applicant-user-id", 100L);
        String authToken = opt.getOrDefault("token", "");
        String tenantId = tenantIdOf(opt);
        String label = opt.getOrDefault("label", mode + "-" + concurrency);
        String outFile = opt.getOrDefault("out", "");
        boolean skipPrepare = Boolean.parseBoolean(opt.getOrDefault("skip-prepare", "false"));
        boolean diagOnly = Boolean.parseBoolean(opt.getOrDefault("diag-only", "false"));
        boolean perTx = Boolean.parseBoolean(opt.getOrDefault("per-tx", "false"));

        // 单据预算：并发数 × 计时秒数，再加 50% 余量（预热期也在消耗单据，且实际 QPS 可能高于估算）。
        // 单据不够的后果是「计时中段开始出现 REQUISITION_STATUS_INVALID」——那不是业务缺陷，
        // 却会污染成功率统计，所以这里宁可多备。
        int requiredRequisitions = skipPrepare ? 0
                : (int) Math.min(300_000L, (long) concurrency * (measureSeconds + warmupSeconds) * 3 / 2 + 200);

        System.out.println("================== buildcloud perf harness ==================");
        System.out.println("label            : " + label);
        System.out.println("mode (declared)  : " + mode);
        System.out.println("base-url         : " + baseUrl);
        System.out.println("concurrency      : " + concurrency);
        System.out.println("warmup / measure : " + warmupSeconds + "s / " + measureSeconds + "s");
        System.out.println("project/material : " + projectId + " / " + materialId);
        System.out.println("reqs to prepare  : " + requiredRequisitions);
        System.out.println("=============================================================");

        ObjectMapper mapper = new ObjectMapper();
        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)     // 网关侧对 h2c 支持取决于版本，压测用 1.1 排除变量
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        // 自动登录取 token（推荐）：基座 access token 约 30 分钟过期，压测一轮（多档 + 造数）很容易跨过，
        // 中途过期会让 PREPARE 全部 401 —— 白等半小时才发现。这里在启动时先登录拿一个新 token。
        String loginUser = opt.getOrDefault("login-username", "");
        String loginPass = opt.getOrDefault("login-password", "");
        if (!loginUser.isEmpty()) {
            authToken = login(http, mapper, baseUrl, tenantId, loginUser, loginPass);
            System.out.println("[AUTH] 已登录 " + loginUser + "，token 长度 " + authToken.length());
        }

        // ---------- 阶段 1：PREPARE ----------
        long[] requisitionIds;
        if (skipPrepare) {
            requisitionIds = new long[0];
            System.out.println("[PREPARE] skipped");
        } else {
            requisitionIds = prepare(http, mapper, baseUrl, projectId, materialId,
                    applicantUserId, tenantId, authToken, requiredRequisitions);
            System.out.println("[PREPARE] done, prepared=" + requisitionIds.length);
        }

        // ---------- 阶段 0（可选）：DIAG —— "谁在排队"的最小实验 ----------
        // 并发 C 个线程、每线程只发 1 个请求，记录全部返回耗时。
        // 用途：当正式压测出现"吞吐不随并发提升"时，用它区分两种截然不同的原因：
        //   ① 服务端串行化（如 V1 的行锁）→ 第 k 个请求要等前面 k-1 个做完，最慢请求 ≈ C × 单请求耗时；
        //   ② 客户端/环境在排队（连接上限、CPU 争抢）→ 与①的表现很像，但慢在全链路而非业务锁。
        // 两者在"分位耗时 / 并发数"上的斜率不同，是报告里判断瓶颈的关键证据。
        if (diagOnly && requisitionIds.length > 0) {
            diagRun(http, mapper, baseUrl, tenantId, authToken, requisitionIds,
                    concurrency, outFile, label, mode);
            return;
        }

        // ---------- 阶段 2 + 3 ----------
        Result result = run(http, mapper, baseUrl, tenantId, authToken,
                requisitionIds, concurrency, warmupSeconds, measureSeconds, label);

        // ---------- 输出 ----------
        ObjectNode report = mapper.createObjectNode();
        report.put("label", label);
        report.put("declaredMode", mode);
        report.put("baseUrl", baseUrl);
        report.put("concurrency", concurrency);
        report.put("warmupSeconds", warmupSeconds);
        report.put("measureSeconds", measureSeconds);
        report.put("prepared", requisitionIds.length);
        report.put("totalRequests", result.total);
        report.put("successRequests", result.success);
        report.put("qps", round(result.qps));
        report.put("successRate", round(result.total == 0 ? 0 : result.success * 100.0 / result.total));
        report.put("p50Ms", round(result.p50));
        report.put("p95Ms", round(result.p95));
        report.put("p99Ms", round(result.p99));
        report.put("maxMs", round(result.max));
        report.put("meanMs", round(result.mean));
        report.put("measureWallSeconds", round(result.wallSeconds));
        ObjectNode errors = report.putObject("errorsByCode");
        result.errorsByCode.forEach(errors::put);
        ObjectNode samples = report.putObject("sampleErrors");
        result.sampleErrors.forEach(samples::put);

        String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(report);
        System.out.println("-------------------- RESULT (json) --------------------");
        System.out.println(json);
        if (!outFile.isEmpty()) {
            java.nio.file.Files.writeString(java.nio.file.Path.of(outFile), json, StandardCharsets.UTF_8);
            System.out.println("[write] " + outFile);
        }
    }

    // ==================================================================================
    // PREPARE：顺序建单
    // ==================================================================================

    private static long[] prepare(HttpClient http, ObjectMapper mapper, String baseUrl, long projectId,
                                  long materialId, long applicantUserId, String tenantId, String token,
                                  int count) throws Exception {
        long[] ids = new long[count];
        String body = "{\"projectId\":" + projectId
                + ",\"applicantUserId\":" + applicantUserId
                + ",\"remark\":\"perf\","
                + "\"items\":[{\"materialId\":" + materialId + ",\"quantity\":1}]}";
        long started = System.nanoTime();
        int failures = 0;
        String firstError = null;
        for (int i = 0; i < count; i++) {
            HttpRequest req = jsonRequest(baseUrl + "/admin-api/buildcloud-material/requisition/create",
                    body, tenantId, token);
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode node = mapper.readTree(resp.body());
            int code = node.path("code").asInt(-999);
            if (resp.statusCode() == 200 && code == 0) {
                ids[i] = node.path("data").asLong(0);
            } else {
                failures++;
                if (firstError == null) {
                    firstError = "http=" + resp.statusCode() + " body=" + truncate(resp.body(), 300);
                }
                ids[i] = -1;
            }
        }
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        System.out.printf("[PREPARE] created=%d failed=%d elapsed=%dms (%.0f req/s)%n",
                count - failures, failures, elapsedMs, count * 1000.0 / Math.max(1, elapsedMs));
        if (failures > 0) {
            System.out.println("[PREPARE] 首次建单失败样例：" + firstError);
            throw new IllegalStateException("建单阶段有 " + failures + " 次失败 —— 环境未就绪或鉴权/参数不对，"
                    + "此时压测数字没有意义，直接中止。");
        }
        // 过滤掉占位 -1（理论上不会走到，因为上面已 throw）
        long[] valid = Arrays.stream(ids).filter(v -> v > 0).toArray();
        return valid;
    }

    // ==================================================================================
    // DIAG：并发 C 个线程各发 1 个请求，看"排队现象"
    // ==================================================================================

    private static int diagRun(HttpClient http, ObjectMapper mapper, String baseUrl, String tenantId,
                               String token, long[] requisitionIds, int concurrency,
                               String outFile, String label, String mode) throws Exception {
        int n = Math.min(concurrency, requisitionIds.length);
        int[] latency = new int[n];
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger fail = new AtomicInteger();
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        final long[] startHolder = new long[1];
        for (int i = 0; i < n; i++) {
            final int idx = i;
            Thread t = new Thread(() -> {
                try {
                    ready.countDown();
                    go.await();
                    long t0 = System.nanoTime();
                    HttpRequest req = request(baseUrl + "/admin-api/buildcloud-material/requisition/submit?id="
                            + requisitionIds[idx], tenantId, token);
                    HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    int code = resp.statusCode() == 200 ? mapper.readTree(resp.body()).path("code").asInt(-1) : -resp.statusCode();
                    if (code == 0) {
                        ok.incrementAndGet();
                    } else {
                        fail.incrementAndGet();
                    }
                    latency[idx] = (int) ((System.nanoTime() - t0) / 1_000_000L);
                } catch (Exception e) {
                    fail.incrementAndGet();
                    latency[idx] = -1;
                } finally {
                    done.countDown();
                }
            }, "diag-" + idx);
            t.setDaemon(true);
            t.start();
        }
        ready.await(60, TimeUnit.SECONDS);
        startHolder[0] = System.nanoTime();
        go.countDown();
        done.await(300, TimeUnit.SECONDS);
        double wall = (System.nanoTime() - startHolder[0]) / 1_000_000_000.0;

        int[] sorted = Arrays.stream(latency).filter(v -> v >= 0).sorted().toArray();
        ObjectNode out = mapper.createObjectNode();
        out.put("label", label);
        out.put("declaredMode", mode);
        out.put("diagConcurrency", n);
        out.put("success", ok.get());
        out.put("fail", fail.get());
        out.put("wallSeconds", round(wall));
        out.put("effectiveQps", round(ok.get() / Math.max(0.001, wall)));
        out.put("p50Ms", round(percentile(sorted, 50)));
        out.put("p95Ms", round(percentile(sorted, 95)));
        out.put("p99Ms", round(percentile(sorted, 99)));
        out.put("minMs", sorted.length == 0 ? 0 : sorted[0]);
        out.put("maxMs", sorted.length == 0 ? 0 : sorted[sorted.length - 1]);
        out.put("avgMs", round(Arrays.stream(sorted).average().orElse(0)));
        System.out.println("-------------------- DIAG RESULT --------------------");
        System.out.println(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(out));
        if (outFile != null && !outFile.isEmpty()) {
            java.nio.file.Files.writeString(java.nio.file.Path.of(outFile), out.toPrettyString(), StandardCharsets.UTF_8);
            System.out.println("[write] " + outFile);
        }
        return 0;
    }

    // ==================================================================================
    // 预热 + 计时
    // ==================================================================================

    private static Result run(HttpClient http, ObjectMapper mapper, String baseUrl, String tenantId,
                              String token, long[] requisitionIds, int concurrency,
                              int warmupSeconds, int measureSeconds, String label) throws Exception {
        if (requisitionIds.length < 100) {
            throw new IllegalStateException("备好的单据只有 " + requisitionIds.length
                    + " 张，不足以支撑并发 " + concurrency + " 的计时窗口");
        }
        AtomicLong cursor = new AtomicLong(0);
        AtomicBoolean measuring = new AtomicBoolean(false);
        AtomicBoolean stop = new AtomicBoolean(false);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(concurrency);

        // 每线程一个 worker：自己的耗时数组写进自己的槽位，最后合并排序算分位数。
        // 关键：**用上界预估容量**，避免计时中扩容带来的抖动（扩容发生在热路径上是压测自身的噪声源）。
        int capPerThread = Math.max(64, (measureSeconds + warmupSeconds) * 200 / Math.max(1, concurrency) + 64);
        WorkerStat[] stats = new WorkerStat[concurrency];
        for (int i = 0; i < concurrency; i++) {
            stats[i] = new WorkerStat(capPerThread);
        }

        List<Thread> threads = new ArrayList<>(concurrency);
        for (int i = 0; i < concurrency; i++) {
            final int idx = i;
            Thread t = new Thread(() -> {
                try {
                    ready.countDown();
                    go.await();
                    workerLoop(http, mapper, baseUrl, tenantId, token, requisitionIds, cursor,
                            measuring, stop, stats[idx]);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    finished.countDown();
                }
            }, "perf-" + label + "-" + i);
            t.setDaemon(true);
            threads.add(t);
            t.start();
        }

        System.out.println("[WARMUP] 等待 " + concurrency + " 个线程就绪…");
        ready.await(60, TimeUnit.SECONDS);
        System.out.println("[WARMUP] 线程就绪，开始预热 " + warmupSeconds + " 秒（不计入统计）");
        go.countDown();
        Thread.sleep(warmupSeconds * 1000L);

        System.out.println("[MEASURE] 开始计时 " + measureSeconds + " 秒");
        long wallStart = System.nanoTime();
        measuring.set(true);
        Thread.sleep(measureSeconds * 1000L);
        measuring.set(false);
        long wallEnd = System.nanoTime();
        stop.set(true);
        finished.await(30, TimeUnit.SECONDS);

        // ---------- 汇总 ----------
        // 注意：分位数只对**成功请求**计算（失败请求的耗时没有业务意义，
        // 把「立刻被拒绝」的请求混进 P99 会让数字凭空变好看），因此这里只合并 successLatencies。
        Result r = new Result();
        r.wallSeconds = (wallEnd - wallStart) / 1_000_000_000.0;
        int totalSuccess = 0;
        for (WorkerStat st : stats) {
            totalSuccess += st.successSize;
            r.total += st.total;
            r.success += st.success;
            st.errorsByCode.forEach((k, v) -> r.errorsByCode.merge(k, v, Long::sum));
            st.sampleErrors.forEach(r.sampleErrors::putIfAbsent);
        }
        int[] lat = new int[totalSuccess];
        int lp = 0;
        for (WorkerStat st : stats) {
            System.arraycopy(st.successLatencies, 0, lat, lp, st.successSize);
            lp += st.successSize;
        }
        Arrays.sort(lat);
        r.p50 = percentile(lat, 50);
        r.p95 = percentile(lat, 95);
        r.p99 = percentile(lat, 99);
        r.max = lat.length == 0 ? 0 : lat[lat.length - 1];
        long sum = 0;
        for (int v : lat) { sum += v; }
        r.mean = lat.length == 0 ? 0 : (double) sum / lat.length;
        r.qps = r.success / Math.max(0.001, r.wallSeconds);

        System.out.printf("[RESULT] total=%d success=%d fail=%d wall=%.2fs qps=%.1f successRate=%.2f%% "
                        + "p50=%.2fms p95=%.2fms p99=%.2fms max=%.2fms mean=%.2fms%n",
                r.total, r.success, r.total - r.success, r.wallSeconds, r.qps,
                r.total == 0 ? 0 : r.success * 100.0 / r.total, r.p50, r.p95, r.p99, r.max, r.mean);
        if (!r.errorsByCode.isEmpty()) {
            System.out.println("[RESULT] errorsByCode=" + r.errorsByCode);
        }
        return r;
    }

    /**
     * nearest-rank 分位数（无插值）：P99 对「最慢的那批」比插值法更不敏感 */
    private static double percentile(int[] sorted, int pct) {
        if (sorted.length == 0) {
            return 0;
        }
        int rank = (int) Math.ceil(pct / 100.0 * sorted.length);
        int idx = Math.min(sorted.length - 1, Math.max(0, rank - 1));
        return sorted[idx];
    }

    /**
     * 预热/计时共用的 worker（写回本档统计槽位）
     *
     * <p>= "谁在排队"的核心证据：每个线程按 cursor 递增取号。如果实测打出去的最大序号
     * 只比「并发数」大一点点，说明 **唯一瓶颈是每档单据准备不足**（服务端拿到多少个序号，
     * 就只提交了多少张新单）；如果服务端每秒能推进的序号数就是它的吞吐上限，
     * 那么「准备不足」只是现象，不是原因。</p>
     */
    private static void workerLoop(HttpClient http,
                                   ObjectMapper mapper,
                                   String baseUrl,
                                   String tenantId,
                                   String token,
                                   long[] requisitionIds,
                                   AtomicLong cursor,
                                   AtomicBoolean measuring,
                                   AtomicBoolean stop,
                                   WorkerStat st) {
        while (!stop.get()) {
            long seq = cursor.getAndIncrement();
            long id = requisitionIds[(int) (seq % requisitionIds.length)];
            // 注意：这里用取模回绕。若单据在计时窗口内被耗尽（预热期已提交过），
            // 会回绕到已提交过的单，结果是被状态 CAS 拒绝 —— 报告里出现大量
            // REQUISITION_STATUS_INVALID 的非零计数时，先怀疑单据预算不足。
            long t0 = System.nanoTime();
            int code;
            String msg;
            try {
                HttpRequest req = request(baseUrl + "/admin-api/buildcloud-material/requisition/submit?id=" + id,
                        tenantId, token);
                HttpResponse<String> resp = http.send(req,
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() != 200) {
                    code = -resp.statusCode();
                    msg = "http " + resp.statusCode();
                } else {
                    JsonNode node = mapper.readTree(resp.body());
                    code = node.path("code").asInt(-1000);
                    msg = node.path("msg").asText("");
                }
            } catch (Exception e) {
                code = -1;
                msg = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            long us = (System.nanoTime() - t0) / 1_000L;
            // 只在计时窗口内统计；预热期的请求直接丢弃
            if (measuring.get()) {
                st.record(us / 1000L, code == 0, code, msg);
            }
        }
    }

    // ==================================================================================
    // 登录（拿 access token）
    // ==================================================================================

    /**
     * 调基座 /admin-api/system/auth/login 换 accessToken
     *
     * <p>为什么 harness 自己登录：access token 约 30 分钟过期，而一轮对照压测（两档 × 1 分钟
     * 计时 + 10 秒预热 + 数万张单据的 PREPARE）轻松跨过半小时。token 过期后 PREPARE 全部
     * 返回 401，要白等几十分钟才暴露——所以每档启动时自己换一个新 token。</p>
     *
     * @throws IllegalStateException 登录失败（环境/账号问题，此时压测无意义，直接中止）
     */
    private static String login(HttpClient http, ObjectMapper mapper, String baseUrl, String tenantId,
                                String username, String password) throws Exception {
        String body = "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}";
        HttpRequest req = jsonRequest(baseUrl + "/admin-api/system/auth/login", body, tenantId, "");
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode node = mapper.readTree(resp.body());
        String token = node.path("data").path("accessToken").asText("");
        if (resp.statusCode() != 200 || node.path("code").asInt(-1) != 0 || token.isEmpty()) {
            throw new IllegalStateException("登录失败（http=" + resp.statusCode() + "）：" + truncate(resp.body(), 300));
        }
        return token;
    }

    private static String tenantIdOf(Map<String, String> opt) {
        return opt.getOrDefault("tenant-id", "1");
    }

    // ==================================================================================
    // HTTP 辅助
    // ==================================================================================

    private static HttpRequest request(String url, String tenantId, String token) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.noBody())   // /submit 用 @RequestParam，无请求体
                .header("tenant-id", tenantId)
                .header("Accept", "application/json");
        if (token != null && !token.isEmpty()) {
            b.header("Authorization", "Bearer " + token);
        }
        return b.build();
    }

    private static HttpRequest jsonRequest(String url, String body, String tenantId, String token) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("tenant-id", tenantId)
                .header("Accept", "application/json");
        if (token != null && !token.isEmpty()) {
            b.header("Authorization", "Bearer " + token);
        }
        return b.build();
    }

    // ==================================================================================
    // 内部类型
    // ==================================================================================

    private static final class WorkerStat {
        /** 成功请求的耗时（毫秒，已截断到 MAX_LATENCY_BUCKET_MS 上界） */
        final int[] successLatencies;
        int successSize;
        long total;
        long success;
        long totalAttempts;
        final Map<String, Long> errorsByCode = new LinkedHashMap<>();
        final Map<String, String> sampleErrors = new LinkedHashMap<>();

        WorkerStat(int capacity) {
            this.successLatencies = new int[capacity];
        }

        void record(long latencyMs, boolean ok, int code, String msg) {
            total++;
            int l = (int) Math.min(MAX_LATENCY_BUCKET_MS, Math.max(0, latencyMs));
            if (ok) {
                success++;
                if (successSize < successLatencies.length) {
                    successLatencies[successSize++] = l;
                }
            } else {
                String key = String.valueOf(code);
                errorsByCode.merge(key, 1L, Long::sum);
                if (sampleErrors.size() < 5 && msg != null && !msg.isEmpty()) {
                    sampleErrors.putIfAbsent(key, truncate(msg, 200));
                }
            }
        }
    }

    private static final class Result {
        long total;
        long success;
        double qps;
        double p50;
        double p95;
        double p99;
        double max;
        double mean;
        double wallSeconds;
        final Map<String, Long> errorsByCode = new LinkedHashMap<>();
        final Map<String, String> sampleErrors = new LinkedHashMap<>();
    }

    // ==================================================================================
    // 参数解析
    // ==================================================================================

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> map = new LinkedHashMap<>();
        for (String a : args) {
            if (!a.startsWith("--")) {
                continue;
            }
            String body = a.substring(2);
            int eq = body.indexOf('=');
            if (eq < 0) {
                map.put(body, "true");
            } else {
                map.put(body.substring(0, eq), body.substring(eq + 1));
            }
        }
        return map;
    }

    private static int intOpt(Map<String, String> m, String k, int d) {
        String v = m.get(k);
        return v == null ? d : Integer.parseInt(v.trim());
    }

    private static long longOpt(Map<String, String> m, String k, long d) {
        String v = m.get(k);
        return v == null ? d : Long.parseLong(v.trim());
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String truncate(String s, int n) {
        if (s == null) {
            return "";
        }
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    private PerfSubmitHarness() {
    }
}
