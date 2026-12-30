-- 仅用于本机合成数据。默认禁用且总额度为零。外部模型请按 README 配置域名、费率与凭据变量名。
INSERT INTO atd_model_profile
    (profile_name, profile_version, endpoint, model, key_env, timeout_ms, max_output_tokens,
     input_usd_per_million, output_usd_per_million, budget_usd, call_limit_usd, disable_thinking, enabled)
VALUES
    ('local-test', 1, 'http://127.0.0.1:19400/v1/chat/completions', 'mock', '', 15000, 256,
     0, 0, 0, 0, FALSE, FALSE);
