package com.remond.speechgateway.provider.atd.store;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.remond.speechgateway.provider.atd.store.StoreException.Reason.*;

/** 仅在单独准备的临时 MySQL 实例手动运行，不随普通构建连接数据库。 */
public final class MysqlStoreProbe {
    private final MysqlVoiceStore.Connections db;
    private final String profile = "probe_" + UUID.randomUUID().toString().replace("-", "");

    public static void main(String[] args) throws Exception {
        String url = System.getenv("MJSIP_ATD_DB_URL");
        if (args.length != 1 || !"--isolated".equals(args[0]) || url == null
                || !url.startsWith("jdbc:mysql://127.0.0.1:")
                || !"true".equals(System.getenv("MJSIP_ATD_ALLOW_LOCAL_LLM")))
            throw new IllegalStateException("Probe requires isolated loopback MySQL and local model mode");
        new MysqlStoreProbe(MysqlConnections.fromEnvironment()).run();
    }

    private MysqlStoreProbe(MysqlVoiceStore.Connections db) { this.db = db; }

    private MysqlVoiceStore service() { return new MysqlVoiceStore(db, profile); }

    private void run() throws Exception {
        try (var c = db.open(); var p = c.prepareStatement("""
                INSERT INTO atd_model_profile
                    (profile_name,profile_version,endpoint,model,key_env,timeout_ms,max_output_tokens,
                     input_usd_per_million,output_usd_per_million,budget_usd,call_limit_usd,disable_thinking,enabled)
                VALUES (?,1,'http://127.0.0.1:19400/v1/chat/completions','mock','',15000,100,1,1,0.0008,0,0,1)
                """)) {
            p.setString(1, profile);
            check(p.executeUpdate() == 1);
        }
        var store = service();
        var before = store.load();
        var pool = Executors.newFixedThreadPool(8);
        var winners = new ArrayList<Reservation>();
        try {
            var start = new CountDownLatch(1);
            var futures = new ArrayList<Future<Reservation>>();
            for (int i = 0; i < 24; i++) {
                String id = "race-" + i;
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        return service().reserve(before, "one-call", id, 100);
                    } catch (StoreException e) {
                        if (e.reason() != BUDGET) throw e;
                        return null;
                    }
                }));
            }
            start.countDown();
            for (var future : futures) {
                var result = future.get(15, TimeUnit.SECONDS);
                if (result != null) winners.add(result);
            }
            check(winners.size() == 4);
            balance("0.000800", 4);
            var release = new ArrayList<Future<?>>();
            for (int i = 0; i < 8; i++) {
                release.add(pool.submit(() -> service().settle(winners.get(0), Usage.unsent())));
            }
            for (var f : release) f.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
        balance("0.000600", 4);
        expect(DUPLICATE_REQUEST, () -> store.reserve(before, "other", winners.get(0).requestId(), 100));
        expect(SETTLEMENT_CONFLICT, () -> store.settle(winners.get(0), Usage.actual(1, 2)));
        var second = winners.get(1);
        store.settle(second, Usage.actual(10, 20));
        service().settle(second, Usage.actual(10, 20));
        expect(SETTLEMENT_CONFLICT, () -> store.settle(second, Usage.actual(20, 10)));
        expect(RESERVATION_MISMATCH, () -> store.settle(new Reservation(profile,
                "different-call", second.requestId(), second.reservedUsd()), Usage.unsent()));
        var third = winners.get(2);
        store.settle(third, Usage.unknown());
        expect(SETTLEMENT_CONFLICT, () -> service().settle(third, Usage.unsent()));
        balance("0.000430", 4);

        // 新费率只用于新请求。未收到凭据或停用后仍允许结算已有请求。
        try (var c = db.open(); var p = c.prepareStatement("""
                UPDATE atd_model_profile SET profile_version=2, input_usd_per_million=2,
                    output_usd_per_million=2, budget_usd=0.001, call_limit_usd=0.000400 WHERE profile_name=?
                """)) {
            p.setString(1, profile);
            check(p.executeUpdate() == 1);
        }
        expect(STALE_PROFILE, () -> service().reserve(before, "next", "stale", 100));
        service().settle(third, Usage.actual(15, 5));
        balance("0.000250", 4);
        var current = store.load();
        var fifth = store.reserve(current, "next", "fresh", 100);
        expect(CALL_LIMIT, () -> service().reserve(current, "next", "limited", 0));
        balance("0.00065", 5);
        try (var c = db.open(); var p = c.prepareStatement("UPDATE atd_model_profile SET enabled=0 WHERE profile_name=?")) {
            p.setString(1, profile);
            check(p.executeUpdate() == 1);
        }
        expect(DISABLED, store::load);
        service().settle(fifth, Usage.actual(10, 20));
        service().settle(winners.get(3), Usage.actual(10, 20));
        balance("0.000140", 5);
        System.out.println("PASS MySQL: 4/24 concurrent reservations, isolated limits, idempotency, "
                + "unknown usage, stale versions, original rates, disabled profile, balance=0.000140");
    }

    private void balance(String expected, int rowCount) throws Exception {
        try (var c = db.open(); var p = c.prepareStatement("""
                SELECT p.allocated_usd, SUM(r.charged_usd), COUNT(*)
                  FROM atd_model_profile p JOIN atd_model_request r ON p.profile_name=r.profile_name
                 WHERE p.profile_name=? GROUP BY p.allocated_usd
                """)) {
            p.setString(1, profile);
            try (var r = p.executeQuery()) {
                check(r.next() && r.getBigDecimal(1).compareTo(new BigDecimal(expected)) == 0
                        && r.getBigDecimal(1).compareTo(r.getBigDecimal(2)) == 0 && r.getInt(3) == rowCount);
            }
        }
    }

    private static void expect(StoreException.Reason reason, Runnable operation) {
        try {
            operation.run();
        } catch (StoreException e) {
            if (e.reason() == reason) return;
            throw e;
        }
        throw new AssertionError("Expected " + reason);
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Unexpected MySQL store state");
    }
}
