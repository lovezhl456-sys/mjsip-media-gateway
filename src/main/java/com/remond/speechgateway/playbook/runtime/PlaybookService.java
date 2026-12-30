package com.remond.speechgateway.playbook.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.config.SipRoutingProperties;
import com.remond.speechgateway.playbook.FlowPort;
import com.remond.speechgateway.playbook.store.PlaybookCatalog;
import com.remond.speechgateway.playbook.store.RunStore;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** 应用只在显式标记的 ATD 分机上启动剧本。请求、计时、归档和回调各自隔离。 */
@Component
public final class PlaybookService implements AutoCloseable {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(PlaybookService.class);
    private final Set<String> numbers;
    private final PlaybookCatalog catalog;
    private final RunStore runs;
    private final ObjectProvider<SeatAccess> access;
    private final BusinessAdapter business;
    private final AtomicInteger archiveErrors = new AtomicInteger();
    private final ThreadPoolExecutor workers = pool("playbook-request", 4, 32);
    private final ThreadPoolExecutor archive = pool("playbook-archive", 1, 128);
    private final ScheduledThreadPoolExecutor delivery = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("playbook-delivery").factory());
    final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("playbook-deadlines").factory());

    public PlaybookService(SipRoutingProperties routing, ObjectMapper json, Environment env,
                           ObjectProvider<SeatAccess> access) throws IOException {
        this.access = access;
        numbers = routing.routes().entrySet().stream().filter(e -> e.getValue().playbook())
                .map(java.util.Map.Entry::getKey).collect(Collectors.toUnmodifiableSet());
        if (numbers.isEmpty()) {
            catalog = null;
            runs = null;
            business = null;
            return;
        }
        // 目录损坏或被另一进程占用时仍锁定这些号码，绝不能降级到普通模型对话。
        Configured selected = null;
        try {
            selected = configure(numbers, json, env);
        } catch (IOException | RuntimeException invalid) {
            LOG.error("剧本分机不可用，请核对配置、版本目录和占用状态。保留其他分机。原因类型 {}",
                    invalid.getClass().getSimpleName());
        }
        catalog = selected == null ? null : selected.catalog();
        runs = selected == null ? null : selected.runs();
        business = selected == null ? null : selected.business();
        deadlines.setRemoveOnCancelPolicy(true);
        if (enabled() && !business.demo()) delivery.scheduleWithFixedDelay(this::deliver, 200, 500, TimeUnit.MILLISECONDS);
    }

    private record Configured(PlaybookCatalog catalog, RunStore runs, BusinessAdapter business) {}

    private static Configured configure(Set<String> numbers, ObjectMapper json, Environment env) throws IOException {
        var home = Path.of(env.getRequiredProperty("gateway.playbooks.directory"));
        String number = env.getProperty("gateway.playbooks.seed-number", "");
        String seed = env.getProperty("gateway.playbooks.seed-file", "");
        String source = "";
        if (!seed.isBlank() && !Files.exists(home.resolve("catalog.json"))) {
            Path file = Path.of(seed);
            if (number.isBlank() || !file.isAbsolute() || !Files.isRegularFile(file) || Files.size(file) > 196608)
                throw new IllegalArgumentException("首次装配需要有效的剧本文件和号码");
            source = Files.readString(file);
        }
        var business = new BusinessAdapter(json, env.getProperty("gateway.playbooks.business-port", Integer.class, 0),
                env.getProperty("gateway.playbooks.timeout-ms", Integer.class, 2500));
        var catalog = new PlaybookCatalog(home, numbers, json, number, source);
        try {
            return new Configured(catalog, new RunStore(home, json), business);
        } catch (IOException | RuntimeException failure) {
            catalog.close();
            throw failure;
        }
    }

    private static ThreadPoolExecutor pool(String name, int size, int capacity) {
        var executor = new ThreadPoolExecutor(size, size, 20, TimeUnit.SECONDS, new ArrayBlockingQueue<>(capacity),
                Thread.ofPlatform().daemon().name(name + "-", 1).factory());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    public boolean enabled() { return catalog != null; }
    public PlaybookCatalog catalog() { return catalog; }
    public RunStore runs() { return runs; }
    public boolean demo() { return business.demo(); }
    public int archiveErrors() { return archiveErrors.get(); }

    public boolean hasSeat() {
        SeatAccess service = access.getIfAvailable();
        return service != null && service.available();
    }

    public boolean manages(String number) { return number != null && numbers.contains(number); }
    public boolean configured() { return !numbers.isEmpty(); }

    public LivePlaybook open(String number, String sessionId) {
        var book = enabled() ? catalog.select(number) : null;
        if (book == null) throw new IllegalStateException("该剧本分机当前停用");
        return new LivePlaybook(this, book, number, sessionId);
    }

    private void deliver() {
        try {
            for (int i = 0; i < 5 && runs.deliverNext(System.currentTimeMillis(), business::notify); i++) {
                if (Thread.currentThread().isInterrupted()) return;
            }
        } catch (IOException | RuntimeException failure) {
            archiveErrors.incrementAndGet();
        }
    }

    void complete(RunStore.Report report) {
        try {
            archive.execute(() -> {
                try { runs.append(report, business.demo()); }
                catch (IOException | RuntimeException failure) { archiveErrors.incrementAndGet(); }
            });
        } catch (RejectedExecutionException full) {
            archiveErrors.incrementAndGet();
        }
    }

    void worker(Runnable operation) { workers.execute(operation); }
    SeatAccess seats() { return access.getIfAvailable(); }
    int timeout() { return business.timeoutMillis(); }

    BusinessAdapter.Result execute(String id, FlowPort.Request request) {
        if (request.action() == FlowPort.Action.LOOKUP)
            return business.lookup(id, request.fields().get("order_suffix"));
        if (request.action() != FlowPort.Action.SUBMIT) throw new IllegalArgumentException("未知的业务");
        try {
            var prior = runs.reserve(id);
            if (prior != null) return new BusinessAdapter.Result(
                    prior.outcome().equals("submitted") ? "unknown" : prior.outcome(), "deduplicated");
        } catch (IOException failed) {
            archiveErrors.incrementAndGet();
            return new BusinessAdapter.Result("unavailable", "not_dispatched");
        }
        var result = business.submit(id, request.fields());
        try { runs.record(id, result.outcome(), result.reason()); }
        catch (IOException failed) { archiveErrors.incrementAndGet(); }
        return result;
    }

    @Override @PreDestroy public void close() throws IOException {
        deadlines.shutdownNow();
        delivery.shutdownNow();
        workers.shutdown();
        archive.shutdown();
        try {
            if (enabled()) {
                workers.awaitTermination(3L * timeout() + 500, TimeUnit.MILLISECONDS);
                archive.awaitTermination(4, TimeUnit.SECONDS);
                delivery.awaitTermination(2L * timeout() + 500, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            workers.shutdownNow();
            archive.shutdownNow();
            if (catalog != null) catalog.close();
        }
    }
}
