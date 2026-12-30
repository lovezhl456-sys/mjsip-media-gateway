package com.remond.speechgateway.provider.atd.store;

import java.math.BigDecimal;
import java.net.URI;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Objects;

import static com.remond.speechgateway.provider.atd.store.StoreException.Reason.*;

/** 使用同一配置行协调不同 JVM 的预算预占与结算。事务内没有模型调用。 */
public final class MysqlVoiceStore implements VoiceStore {
    @FunctionalInterface
    interface Connections { Connection open() throws SQLException; }

    @FunctionalInterface
    private interface Transaction<T> { T run(Connection connection) throws SQLException; }

    private record ProfileBalance(ModelProfile profile, BigDecimal allocated) {}

    private static final String PROFILE_SQL = """
            SELECT profile_version, endpoint, model, key_env, timeout_ms, max_output_tokens,
                   input_usd_per_million, output_usd_per_million, budget_usd, call_limit_usd,
                   disable_thinking, enabled, allocated_usd
              FROM atd_model_profile WHERE profile_name=?
            """;
    private final Connections connections;
    private final String name;

    public static MysqlVoiceStore fromEnvironment() {
        String profile = System.getenv("MJSIP_ATD_DB_PROFILE");
        return new MysqlVoiceStore(MysqlConnections.fromEnvironment(), profile);
    }

    MysqlVoiceStore(Connections connections, String name) {
        if (!Reservation.validId(name)) throw new StoreException(CONFIGURATION);
        this.name = name;
        this.connections = Objects.requireNonNull(connections);
    }

    @Override public ModelProfile load() {
        try (var c = connections.open()) {
            var balance=read(c, false);
            checkAdmission(balance.profile(), balance.allocated());
            return balance.profile();
        } catch (SQLException e) {
            throw new StoreException(DATABASE);
        }
    }

    // 无正文时只能排除连最短请求也无法承担的配置。真实输入上界仍在预占事务中核验。
    static void checkAdmission(ModelProfile profile, BigDecimal allocated) {
        var minimum=profile.reserveCost(1,profile.maxOutputTokens());
        if (allocated.add(minimum).compareTo(profile.budgetUsd())>0) throw new StoreException(BUDGET);
        if (profile.callLimitUsd().signum()>0 && minimum.compareTo(profile.callLimitUsd())>0)
            throw new StoreException(CALL_LIMIT);
    }

    private ProfileBalance read(Connection c, boolean lock) throws SQLException {
        try (var p = c.prepareStatement(PROFILE_SQL + (lock ? " FOR UPDATE" : ""))) {
            p.setString(1, name);
            try (var r = p.executeQuery()) {
                if (!r.next() || !r.getBoolean("enabled")) throw new StoreException(DISABLED);
                var profile = new ModelProfile(name, r.getLong("profile_version"),
                        URI.create(r.getString("endpoint")), r.getString("model"), r.getString("key_env"),
                        r.getInt("timeout_ms"), r.getInt("max_output_tokens"),
                        r.getBigDecimal("input_usd_per_million"), r.getBigDecimal("output_usd_per_million"),
                        r.getBigDecimal("budget_usd"), r.getBigDecimal("call_limit_usd"),
                        r.getBoolean("disable_thinking"));
                // 预占前验证部署方绑定，防止配置改写后把凭据送到任意端点。
                profile.apiKey();
                return new ProfileBalance(profile, profile.dailyGpt() ? today(c) : r.getBigDecimal("allocated_usd"));
            }
        } catch (IllegalArgumentException e) {
            throw new StoreException(CONFIGURATION);
        }
    }

    // 北京时间请求日。保留原累计列和结算历史，跨项目的最终额度在模型网关逐次预留。
    // created_at 是 TIMESTAMP(6)。直接比较数据库的秒值与东八区日界，避免按服务器时区逐行转换。
    // 预占仍在配置行锁内读取实时总额，未知用量保留，跨日结算仍按请求创建日归属。
    private BigDecimal today(Connection c) throws SQLException {
        try (var p=c.prepareStatement("""
                SELECT COALESCE(SUM(charged_usd),0) FROM atd_model_request
                WHERE profile_name=? AND UNIX_TIMESTAMP(created_at) >=
                    ((UNIX_TIMESTAMP() + 28800) DIV 86400) * 86400 - 28800
                """)) {
            p.setString(1,name);
            try (var r=p.executeQuery()) {
                if (!r.next()) throw new StoreException(DATABASE);
                return r.getBigDecimal(1);
            }
        }
    }

    private <T> T transaction(Transaction<T> task) {
        try (var c = connections.open()) {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            c.setAutoCommit(false);
            try {
                T result = task.run(c);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                try { c.rollback(); } catch (SQLException ignored) { /* 关闭连接，不重发不确定的事务。 */ }
                throw failure;
            }
        } catch (SQLException e) {
            throw new StoreException(e.getErrorCode() == 1062 ? DUPLICATE_REQUEST : DATABASE);
        }
    }

    @Override public Reservation reserve(ModelProfile profile, String callId, String requestId, long inputTokenUpperBound) {
        Objects.requireNonNull(profile);
        BigDecimal amount = profile.reserveCost(inputTokenUpperBound, profile.maxOutputTokens());
        var reservation = new Reservation(name, callId, requestId, amount);
        return transaction(c -> {
            var balance = read(c, true);
            if (!balance.profile().equals(profile)) throw new StoreException(STALE_PROFILE);
            if (balance.allocated().add(amount).compareTo(profile.budgetUsd()) > 0) throw new StoreException(BUDGET);
            if (profile.callLimitUsd().signum() > 0
                    && callTotal(c, callId).add(amount).compareTo(profile.callLimitUsd()) > 0)
                throw new StoreException(CALL_LIMIT);
            try (var p = c.prepareStatement("""
                    INSERT INTO atd_model_request
                        (profile_name, request_id, call_id, profile_version, input_token_limit, output_token_limit,
                         input_usd_per_million, output_usd_per_million, reserved_usd, charged_usd, state)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'RESERVED')
                    """)) {
                p.setString(1, name);
                p.setString(2, requestId);
                p.setString(3, callId);
                p.setLong(4, profile.version());
                p.setLong(5, inputTokenUpperBound);
                p.setInt(6, profile.maxOutputTokens());
                p.setBigDecimal(7, profile.inputUsdPerMillion());
                p.setBigDecimal(8, profile.outputUsdPerMillion());
                p.setBigDecimal(9, amount);
                p.setBigDecimal(10, amount);
                requireOne(p.executeUpdate());
            }
            adjust(c, amount);
            return reservation;
        });
    }

    private BigDecimal callTotal(Connection c, String callId) throws SQLException {
        try (var p = c.prepareStatement("""
                SELECT COALESCE(SUM(charged_usd), 0)
                  FROM atd_model_request WHERE profile_name=? AND call_id=?
                """)) {
            p.setString(1, name);
            p.setString(2, callId);
            try (var r = p.executeQuery()) {
                if (!r.next()) throw new StoreException(DATABASE);
                return r.getBigDecimal(1);
            }
        }
    }

    @Override public void settle(Reservation reservation, Usage usage) {
        Objects.requireNonNull(usage);
        if (!name.equals(reservation.profile())) throw new StoreException(RESERVATION_MISMATCH);
        transaction(c -> {
            // 先锁配置，再锁请求。即使模型已停用或更换了凭据，旧请求仍可按原费率结算。
            try (var p = c.prepareStatement("SELECT profile_name FROM atd_model_profile WHERE profile_name=? FOR UPDATE")) {
                p.setString(1, name);
                try (var r = p.executeQuery()) {
                    if (!r.next()) throw new StoreException(RESERVATION_MISMATCH);
                }
            }
            BigDecimal previous;
            BigDecimal charge;
            try (var p = c.prepareStatement("""
                    SELECT call_id, reserved_usd, charged_usd, state, input_tokens, output_tokens,
                           input_usd_per_million, output_usd_per_million
                      FROM atd_model_request WHERE profile_name=? AND request_id=? FOR UPDATE
                    """)) {
                p.setString(1, name);
                p.setString(2, reservation.requestId());
                try (var r = p.executeQuery()) {
                    if (!r.next() || !r.getString("call_id").equals(reservation.callId())
                            || r.getBigDecimal("reserved_usd").compareTo(reservation.reservedUsd()) != 0)
                        throw new StoreException(RESERVATION_MISMATCH);
                    if (alreadySettled(r, usage)) return null;
                    previous = r.getBigDecimal("charged_usd");
                    charge = switch (usage.state()) {
                        case UNSENT -> BigDecimal.ZERO;
                        case UNKNOWN -> previous;
                        case ACTUAL -> GptTariff.settle(name,r.getBigDecimal("input_usd_per_million"),
                                r.getBigDecimal("output_usd_per_million"), usage);
                    };
                }
            }
            try (var p = c.prepareStatement("""
                    UPDATE atd_model_request SET state=?, input_tokens=?, output_tokens=?, charged_usd=?,
                             settled_at=CURRENT_TIMESTAMP(6) WHERE profile_name=? AND request_id=?
                    """)) {
                p.setString(1, usage.state().name());
                if (usage.state() == Usage.State.ACTUAL) {
                    p.setLong(2, usage.inputTokens());
                    p.setLong(3, usage.outputTokens());
                } else {
                    p.setNull(2, Types.INTEGER);
                    p.setNull(3, Types.INTEGER);
                }
                p.setBigDecimal(4, charge);
                p.setString(5, name);
                p.setString(6, reservation.requestId());
                requireOne(p.executeUpdate());
            }
            // 即便上游报告的数量超出预估，也按真实数量记账，后续预占受更新后的余额限制。
            adjust(c, charge.subtract(previous));
            return null;
        });
    }

    private static boolean alreadySettled(ResultSet r, Usage usage) throws SQLException {
        String state = r.getString("state");
        if ("RESERVED".equals(state)) return false;
        if (usage.state() == Usage.State.UNKNOWN) return true;
        if ("UNKNOWN".equals(state) && usage.state() == Usage.State.ACTUAL) return false;
        if (!usage.state().name().equals(state) || usage.state() == Usage.State.ACTUAL
                && (r.getLong("input_tokens") != usage.inputTokens() || r.getLong("output_tokens") != usage.outputTokens()))
            throw new StoreException(SETTLEMENT_CONFLICT);
        return true;
    }

    private void adjust(Connection c, BigDecimal difference) throws SQLException {
        if (difference.signum() == 0) return;
        try (var p = c.prepareStatement("UPDATE atd_model_profile SET allocated_usd=allocated_usd+? WHERE profile_name=?")) {
            p.setBigDecimal(1, difference);
            p.setString(2, name);
            requireOne(p.executeUpdate());
        }
    }

    private static void requireOne(int count) {
        if (count != 1) throw new StoreException(DATABASE);
    }
}
