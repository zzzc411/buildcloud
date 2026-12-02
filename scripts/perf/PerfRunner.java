package com.buildcloud.perf;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 并发压测器（W8，性能瓶颈定位）
 *
 * <h3>为什么用 Java 写而不是 PowerShell</h3>
 * <p>W8 实测：PowerShell 5.1 的并发模型在压测场景有致命问题：</p>
 * <ul>
 *   <li>{@code Task.WaitAll} 会聚合子任务异常，一个请求失败就整批崩；</li>
 *   <li>{@code Synchronized 哈希表 + $state.ok++} 报「pipeline 创建失败」；</li>
 *   <li>{@code Interlocked::Increment([ref])} 在只读变量上失效；</li>
 *   <li>每条请求起一个 curl 进程，进程创建开销掩盖真实延迟。</li>
 * </ul>
 * <p><b>Java 的 HttpClient 是长连接池 + 原生虚拟线程调度</b>，没有这些问题，
 * 而且能拿到精确的 P50/P95/P99 分位。</p>
 *
 * <h3>用法</h3>
 * <pre>
 *   javac PerfRunner.java
 *   java PerfRunner --url http://127.0.0.1:48085/admin-api --token xxx \
 *        --ids ids.txt --concurrency 100 --seconds 20 --label 直连
 * </pre>
 *
 * @author buildcloud
 */
public class PerfRunner {

    public static void main(String[] args) throws Exception {
        Map<String, String> a = parseArgs(args);
        String url = a.getOrDefault("url", "http://127.0.0.1:48085/admin-api");
        String token = a.get("token");
        String idsFile = a.get("ids");
        int concurrency = Integer.parseInt(a.getOrDefault("concurrency", "100"));
        int seconds = Integer.parseInt(a.getOrDefault("seconds", "20"));
        String label = a.getOrDefault("label", "run");

        if (token == null || idsFile == null) {
            System.err.println("用法：java PerfRunner --url <baseUrl> --token <token> --ids <file> "
                    + "[--concurrency 100] [--seconds 20] [--label 名称]");
            System.exit(1);
        }

        List<String> ids = readIds(idsFile);
        if (ids.isEmpty()) {
            System.err.println("单据列表为空：" + idsFile);
            System.exit(1);
        }

        System.out.printf("[%s] %d 张单可用，%d 并发 × %d 秒%n", label, ids.size(), concurrency, seconds);

        // 长连接池（复用到服务的 TCP 连接，避免每次握手开销）
        //
        // 【W8 关键修复】必须用**守护线程**池，否则 HttpClient 的内部线程
        // 会阻止 JVM 退出，导致压测跑完后进程挂着不退（实测卡了 10+ 分钟）。
        // 表现为：main 线程结束、pool 线程都在 LinkedBlockingQueue.take() 空转。
        ExecutorService httpExecutor = Executors.newFixedThreadPool(concurrency + 4, r -> {
            Thread t = new Thread(r, "http-client");
            t.setDaemon(true);
            return t;
        });
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .executor(httpExecutor)
                .build();

        List<Long> latencies = Collections.synchronizedList(new ArrayList<>(ids.size()));
        AtomicInteger ok = new AtomicInteger();
        AtomicInteger fail = new AtomicInteger();
        AtomicInteger cursor = new AtomicInteger();

        long deadline = System.currentTimeMillis() + seconds * 1000L;
        CountDownLatch done = new CountDownLatch(concurrency);
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);

        long t0 = System.currentTimeMillis();

        for (int w = 0; w < concurrency; w++) {
            pool.submit(() -> {
                try {
                    while (System.currentTimeMillis() < deadline && !Thread.currentThread().isInterrupted()) {
                        int idx = cursor.getAndIncrement();
                        if (idx >= ids.size()) {
                            break;
                        }
                        String submitUrl = url + "/buildcloud-material/requisition/submit?id=" + ids.get(idx);
                        long start = System.nanoTime();
                        try {
                            HttpRequest req = HttpRequest.newBuilder(URI.create(submitUrl))
                                    .header("Authorization", "Bearer " + token)
                                    .header("tenant-id", "1")
                                    .timeout(Duration.ofSeconds(60))
                                    .POST(HttpRequest.BodyPublishers.noBody())
                                    .build();
                            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                            long ms = (System.nanoTime() - start) / 1_000_000;
                            latencies.add(ms);
                            String body = resp.body() == null ? "" : resp.body();
                            if (body.contains("\"code\":0") || body.contains("\"code\": 0")) {
                                ok.incrementAndGet();
                            } else {
                                fail.incrementAndGet();
                            }
                        } catch (Exception e) {
                            long ms = (System.nanoTime() - start) / 1_000_000;
                            latencies.add(ms);
                            fail.incrementAndGet();
                        }
                    }
                } finally {
                    done.countDown();
                }
            });
        }

        // **硬超时保护**：最多等 seconds+30s，超时强制中断
        // （W8 实测：某个 worker 卡在 client.send 上会让整体挂 10 分钟以上）
        boolean completed = done.await(seconds + 30L, TimeUnit.SECONDS);
        if (!completed) {
            System.out.printf("[%s] ⚠️ 超时强制结束（%d/%d worker 完成）%n",
                    label, concurrency - (int) done.getCount(), concurrency);
        }
        pool.shutdownNow();
        pool.awaitTermination(10, TimeUnit.SECONDS);
        httpExecutor.shutdownNow();
        long elapsedMs = System.currentTimeMillis() - t0;

        double elapsedSec = elapsedMs / 1000.0;
        int okCount = ok.get();
        double qps = elapsedSec > 0 ? Math.round(okCount / elapsedSec * 100.0) / 100.0 : 0;

        List<Long> sorted = new ArrayList<>(latencies);
        Collections.sort(sorted);
        long p50 = pct(sorted, 0.50);
        long p95 = pct(sorted, 0.95);
        long p99 = pct(sorted, 0.99);
        long max = sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1);
        long avg = sorted.isEmpty() ? 0
                : Math.round(sorted.stream().mapToLong(Long::longValue).average().orElse(0));

        System.out.printf("[%s] 请求=%d 成功=%d 失败=%d 耗时=%.2fs%n",
                label, latencies.size(), okCount, fail.get(), elapsedSec);
        System.out.printf("[%s] QPS=%.2f  P50=%dms  P95=%dms  P99=%dms  Max=%dms  Avg=%dms%n",
                label, qps, p50, p95, p99, max, avg);

        // JSON 单行输出（供汇总）
        System.out.printf("RESULT {\"label\":\"%s\",\"url\":\"%s\",\"concurrency\":%d,"
                        + "\"ok\":%d,\"fail\":%d,\"total\":%d,\"elapsedSec\":%.2f,\"qps\":%.2f,"
                        + "\"p50\":%d,\"p95\":%d,\"p99\":%d,\"max\":%d,\"avg\":%d}%n",
                label, url, concurrency, okCount, fail.get(), latencies.size(),
                elapsedSec, qps, p50, p95, p99, max, avg);

        // 显式退出：避免任何残留的非守护线程让 JVM 挂着
        System.out.flush();
        System.exit(0);
    }

    private static long pct(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0;
        }
        int i = (int) Math.ceil(sorted.size() * p) - 1;
        i = Math.max(0, Math.min(i, sorted.size() - 1));
        return sorted.get(i);
    }

    private static List<String> readIds(String file) throws Exception {
        List<String> ids = new ArrayList<>();
        for (String line : java.nio.file.Files.readAllLines(java.nio.file.Paths.get(file))) {
            String t = line.trim();
            if (!t.isEmpty()) {
                ids.add(t);
            }
        }
        return ids;
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < args.length - 1; i += 2) {
            if (args[i].startsWith("--")) {
                m.put(args[i].substring(2), args[i + 1]);
            }
        }
        return m;
    }
}
