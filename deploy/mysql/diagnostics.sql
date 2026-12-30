-- 在已选中的日常电话专库中以管理员身份执行。独立于计费表，可重复应用。
CREATE TABLE IF NOT EXISTS atd_call_trace (
    call_id     CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    ledger_id   CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    started_ms  BIGINT NOT NULL,
    payload     JSON NOT NULL,
    PRIMARY KEY (call_id),
    UNIQUE KEY idx_atd_trace_ledger (ledger_id),
    KEY idx_atd_trace_recent (started_ms DESC, call_id DESC),
    CHECK (CHAR_LENGTH(call_id) = 36 AND CHAR_LENGTH(ledger_id) = 36 AND started_ms >= 0),
    CHECK (JSON_TYPE(payload) = 'OBJECT' AND JSON_TYPE(payload->'$.events') = 'ARRAY'
           AND JSON_LENGTH(payload, '$.events') <= 4096)
) ENGINE=InnoDB DEFAULT CHARACTER SET utf8mb4;

GRANT SELECT, INSERT, UPDATE ON atd_call_trace TO 'atd_gateway'@'127.0.0.1';
