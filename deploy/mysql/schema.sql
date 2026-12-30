-- 在独立、已选定的 MySQL 8.4 库内初始化。服务不自行创建库、用户或表。
CREATE TABLE IF NOT EXISTS atd_model_profile (
    profile_name             VARCHAR(128) NOT NULL,
    profile_version          BIGINT NOT NULL,
    endpoint                 VARCHAR(512) NOT NULL,
    model                    VARCHAR(128) NOT NULL,
    key_env                  VARCHAR(128) NOT NULL,
    timeout_ms               INT NOT NULL,
    max_output_tokens        INT NOT NULL,
    input_usd_per_million    DECIMAL(17,6) NOT NULL,
    output_usd_per_million   DECIMAL(17,6) NOT NULL,
    budget_usd               DECIMAL(30,12) NOT NULL,
    call_limit_usd           DECIMAL(30,12) NOT NULL DEFAULT 0,
    disable_thinking         BOOLEAN NOT NULL DEFAULT FALSE,
    enabled                  BOOLEAN NOT NULL DEFAULT FALSE,
    allocated_usd            DECIMAL(30,12) NOT NULL DEFAULT 0,
    updated_at               TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (profile_name),
    CHECK (profile_version > 0 AND timeout_ms BETWEEN 1 AND 120000),
    CHECK (max_output_tokens BETWEEN 1 AND 1048576),
    CHECK (input_usd_per_million >= 0 AND output_usd_per_million >= 0),
    CHECK (budget_usd >= 0 AND call_limit_usd >= 0 AND allocated_usd >= 0),
    CHECK (disable_thinking IN (0,1) AND enabled IN (0,1))
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;

CREATE TABLE IF NOT EXISTS atd_model_request (
    profile_name             VARCHAR(128) NOT NULL,
    request_id               VARCHAR(128) NOT NULL,
    call_id                  VARCHAR(128) NOT NULL,
    profile_version          BIGINT NOT NULL,
    input_token_limit        INT NOT NULL,
    output_token_limit       INT NOT NULL,
    input_usd_per_million    DECIMAL(17,6) NOT NULL,
    output_usd_per_million   DECIMAL(17,6) NOT NULL,
    reserved_usd             DECIMAL(30,12) NOT NULL,
    charged_usd              DECIMAL(30,12) NOT NULL,
    state                    ENUM('RESERVED','ACTUAL','UNKNOWN','UNSENT') NOT NULL,
    input_tokens             INT NULL,
    output_tokens            INT NULL,
    created_at               TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    settled_at               TIMESTAMP(6) NULL,
    PRIMARY KEY (profile_name, request_id),
    KEY idx_atd_call_charge (profile_name, call_id, charged_usd),
    CONSTRAINT fk_atd_request_profile FOREIGN KEY (profile_name) REFERENCES atd_model_profile(profile_name),
    CHECK (input_token_limit >= 0 AND output_token_limit > 0 AND profile_version > 0),
    CHECK (reserved_usd >= 0 AND charged_usd >= 0),
    CHECK ((state = 'ACTUAL' AND input_tokens IS NOT NULL AND output_tokens IS NOT NULL
            AND input_tokens >= 0 AND output_tokens >= 0)
           OR (state <> 'ACTUAL' AND input_tokens IS NULL AND output_tokens IS NULL)),
    CHECK ((state = 'RESERVED') = (settled_at IS NULL)),
    CHECK (state <> 'UNSENT' OR charged_usd = 0),
    CHECK (state NOT IN ('RESERVED', 'UNKNOWN') OR charged_usd = reserved_usd)
) ENGINE=InnoDB DEFAULT CHARACTER SET ascii COLLATE ascii_bin;
