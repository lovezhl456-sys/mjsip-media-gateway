package com.remond.speechgateway.diagnostics;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.remond.speechgateway.provider.atd.store.TraceRepository;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 仅在明确启用的回环进程中运行。一次只处理一条已关闭的快照，失败后由下一轮重试。 */
@Component
public final class DiagnosticStore {
    private final TraceRepository store;
    private final ScheduledExecutorService writer;
    DiagnosticStore(ObjectMapper json) {
        if (!Registry.allowed()) {
            this.store=null;
            this.writer=null;
            return;
        }
        this.store=new TraceRepository(json);
        writer=Executors.newSingleThreadScheduledExecutor(job -> {
            Thread thread=new Thread(job,"atd-diagnostic-store");
            thread.setDaemon(true);
            return thread;
        });
        writer.scheduleWithFixedDelay(this::flush,250,900,TimeUnit.MILLISECONDS);
    }
    TraceRepository repository(){return store;}
    private void flush() { Registry.instance().flush(store::save); }

    @PreDestroy
    void close() {
        if (writer==null) return;
        writer.execute(this::flush);
        writer.shutdown();
        try { if(!writer.awaitTermination(3,TimeUnit.SECONDS))writer.shutdownNow(); }
        catch(InterruptedException interrupted) {writer.shutdownNow();Thread.currentThread().interrupt();}
    }
}
