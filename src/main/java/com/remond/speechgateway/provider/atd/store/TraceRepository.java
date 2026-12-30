package com.remond.speechgateway.provider.atd.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import static com.remond.speechgateway.provider.atd.store.StoreException.Reason.DATABASE;

/** 日常电话诊断。快照由通话记录器脱敏，费用每次使用账本的当前结算状态。 */
public final class TraceRepository {
    private static final int MAX_BYTES = 1 << 20;
    private static final int MAX_EVENTS = 4096;
    private static final String LEGACY = "ledger-";
    private static final Pattern ID = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final TypeReference<LinkedHashMap<String,Object>> DOCUMENT = new TypeReference<>() {};

    // 账本和追踪只允许一对一。第二个 call_id 不能借同一个 ledger_id 覆写其他通话。
    private static final String SAVE = """
            INSERT INTO atd_call_trace (call_id,ledger_id,started_ms,payload) VALUES (?,?,?,?) AS incoming
            ON DUPLICATE KEY UPDATE
              ledger_id=IF(atd_call_trace.call_id=incoming.call_id,incoming.ledger_id,NULL),
              started_ms=incoming.started_ms,
              payload=IF(atd_call_trace.payload->>'$.status' IN ('closed','failed')
                        AND incoming.payload->>'$.status'='live', atd_call_trace.payload, incoming.payload)
            """;

    // 历史记录没有接听时间。仅以第一次请求定位，不能推测通话时长、终态或历史型号。
    private static final String LEDGER = """
            SELECT r.call_id AS ledger_id, FLOOR(MIN(UNIX_TIMESTAMP(r.created_at))*1000) AS started_ms
              FROM atd_model_request r
             WHERE r.profile_name=? AND r.state<>'UNSENT' AND r.call_id REGEXP ?
               AND NOT EXISTS (SELECT 1 FROM atd_call_trace t WHERE t.ledger_id=r.call_id)
            """;
    private static final String INDEX = """
            SELECT call_id, ledger_id, started_ms FROM atd_call_trace
            UNION ALL
            SELECT NULL AS call_id, ledger_id, started_ms FROM (
            """ + LEDGER + " GROUP BY r.call_id) historical";
    private static final String RECENT = INDEX + " ORDER BY started_ms DESC,ledger_id DESC LIMIT ? OFFSET ?";
    private static final String COUNT = "SELECT COUNT(*) FROM (" + INDEX + ") calls";
    private static final String BY_ID = "SELECT call_id, ledger_id, started_ms FROM atd_call_trace WHERE call_id=?";
    private static final String BY_LEDGER = """
            SELECT call_id, ledger_id, started_ms FROM atd_call_trace WHERE ledger_id=?
            UNION ALL
            SELECT NULL AS call_id, ledger_id, started_ms FROM (
            """ + LEDGER + " AND r.call_id=? GROUP BY r.call_id) historical";

    // 先截取当前页的编号再取大字段。主表和结算由同一条 SQL 读取，避免重复计费和逐通往返。
    private static String query(String page) {
        return "WITH page AS (" + page + """
                ), bill AS (
                    SELECT r.call_id, COUNT(*) AS requests,
                           SUM(IF(r.state='ACTUAL',r.charged_usd,0)) AS actual_usd,
                           SUM(IF(r.state IN ('RESERVED','UNKNOWN'),r.charged_usd,0)) AS held_usd,
                           SUM(IFNULL(r.input_tokens,0)) AS input_tokens,
                           SUM(IFNULL(r.output_tokens,0)) AS output_tokens,
                           SUM(r.state='UNKNOWN') AS unknown_count
                      FROM page p JOIN atd_model_request r ON r.call_id=p.ledger_id
                     WHERE r.profile_name=? AND r.state<>'UNSENT'
                     GROUP BY r.call_id
                )
                SELECT p.ledger_id,p.started_ms,t.payload,b.requests,b.actual_usd,b.held_usd,
                       b.input_tokens,b.output_tokens,b.unknown_count
                  FROM page p
                  LEFT JOIN atd_call_trace t ON t.call_id=p.call_id
                  LEFT JOIN bill b ON b.call_id=p.ledger_id
                 ORDER BY p.started_ms DESC,p.ledger_id DESC
                """;
    }

    private final ObjectMapper json;
    private final MysqlVoiceStore.Connections connections;

    public TraceRepository(ObjectMapper json) {
        this(json,MysqlConnections.fromEnvironment());
    }

    TraceRepository(ObjectMapper json,MysqlVoiceStore.Connections connections) {
        this.json=Objects.requireNonNull(json);
        this.connections=Objects.requireNonNull(connections);
    }

    public void save(Map<String,Object> call) {
        if (call==null || !(call.get("id") instanceof String id) || !ID.matcher(id).matches()
                || !(call.get("startedAt") instanceof Number start) || start.longValue()<0
                || !(call.get("events") instanceof List<?> events) || events.size()>MAX_EVENTS
                || !(call.get("source") instanceof String source) || !Set.of("daily","check").contains(source)
                || !(call.get("status") instanceof String status) || !Set.of("live","closed","failed","unknown").contains(status))
            throw invalid();
        Object linked=call.get("ledgerId");
        if (linked!=null && (!(linked instanceof String key) || !ID.matcher(key).matches())) throw invalid();
        var snapshot=new LinkedHashMap<>(call);
        snapshot.remove("billing");
        byte[] data;
        try {
            data=json.writeValueAsBytes(snapshot);
        } catch (JsonProcessingException e) {
            throw invalid();
        }
        if (data.length>MAX_BYTES) throw invalid();
        execute(SAVE,p->{
            p.setString(1,id);
            p.setString(2,linked==null ? id : (String)linked);
            p.setLong(3,start.longValue());
            p.setString(4,new String(data,StandardCharsets.UTF_8));
            p.executeUpdate();
            return null;
        });
    }

    public List<Map<String,Object>> recent(int limit,int offset) {
        if (limit<1 || limit>50 || offset<0) throw invalid();
        return execute(query(RECENT),p->{
            p.setString(1,GptTariff.DAILY);
            p.setString(2,ID.pattern());
            p.setInt(3,limit);
            p.setInt(4,offset);
            p.setString(5,GptTariff.DAILY);
            return rows(p);
        });
    }

    public long count() {
        return execute(COUNT,p->{
            p.setString(1,GptTariff.DAILY);
            p.setString(2,ID.pattern());
            try (var r=p.executeQuery()) {
                if (!r.next()) throw new StoreException(DATABASE);
                return r.getLong(1);
            }
        });
    }

    /** 追踪稍后补齐时，旧账本链接仍指向同一通电话。 */
    public Optional<Map<String,Object>> find(String id) {
        if (id==null) return Optional.empty();
        boolean legacy=id.startsWith(LEGACY);
        String key=legacy ? id.substring(LEGACY.length()) : id;
        if (!ID.matcher(key).matches()) return Optional.empty();
        return execute(query(legacy ? BY_LEDGER : BY_ID),p->{
            p.setString(1,key);
            if (legacy) {
                p.setString(2,GptTariff.DAILY);
                p.setString(3,ID.pattern());
                p.setString(4,key);
            }
            p.setString(legacy ? 5 : 2,GptTariff.DAILY);
            return rows(p).stream().findFirst();
        });
    }

    private List<Map<String,Object>> rows(PreparedStatement p) throws SQLException {
        var result=new ArrayList<Map<String,Object>>();
        try (var r=p.executeQuery()) {
            while (r.next()) {
                String payload=r.getString("payload");
                var entry=payload==null ? historical(r) : json.readValue(payload,DOCUMENT);
                if (r.getLong("requests")>0) entry.put("billing",Map.of(
                        "requests",r.getLong("requests"),"actualUsd",r.getBigDecimal("actual_usd"),
                        "heldUsd",r.getBigDecimal("held_usd"),"unknown",r.getLong("unknown_count"),
                        "inputTokens",r.getLong("input_tokens"),"outputTokens",r.getLong("output_tokens")));
                result.add(entry);
            }
        } catch (JsonProcessingException e) {
            throw new StoreException(DATABASE);
        }
        return List.copyOf(result);
    }

    private static LinkedHashMap<String,Object> historical(ResultSet r) throws SQLException {
        var entry=new LinkedHashMap<String,Object>();
        entry.put("id",LEGACY+r.getString("ledger_id"));
        entry.put("source","ledger");
        entry.put("startedAt",r.getLong("started_ms"));
        entry.put("durationMs",null);
        entry.put("status","unknown");
        entry.put("release","");
        entry.put("model","");
        entry.put("codec","");
        entry.put("events",List.of());
        entry.put("dropped",0);
        return entry;
    }

    @FunctionalInterface
    private interface Operation<T> { T run(PreparedStatement p) throws SQLException; }

    private <T> T execute(String sql,Operation<T> operation) {
        try (var c=connections.open(); var p=c.prepareStatement(sql)) {
            p.setQueryTimeout(3);
            return operation.run(p);
        } catch (SQLException e) {
            throw new StoreException(DATABASE);
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid ATD trace or page");
    }
}
