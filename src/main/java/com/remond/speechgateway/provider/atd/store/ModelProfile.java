package com.remond.speechgateway.provider.atd.store;

import java.math.BigDecimal;
import java.net.URI;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.remond.speechgateway.provider.atd.store.StoreException.Reason.CONFIGURATION;

/** MySQL 仅保存模型连接元数据。允许接收凭据的主机和凭据变量名由部署方在库外指定。 */
public record ModelProfile(String name, long version, URI endpoint, String model, String keyEnv,
        int timeoutMs, int maxOutputTokens, BigDecimal inputUsdPerMillion,
        BigDecimal outputUsdPerMillion, BigDecimal budgetUsd, BigDecimal callLimitUsd,
        boolean disableThinking) {
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "[::1]");
    private static final Pattern KEY_ENV = Pattern.compile("[A-Z][A-Z0-9_]{0,127}");
    private static final Pattern CHAT_PATH = Pattern.compile("/(?:[A-Za-z0-9_-]+/)*chat/completions");

    public ModelProfile {
        if (!Reservation.validId(name) || version < 1 || !validEndpoint(endpoint)
                || model == null || !model.matches("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,127}")
                || keyEnv == null || timeoutMs < 1 || timeoutMs > 120_000
                || maxOutputTokens < 1 || maxOutputTokens > 1_048_576)
            throw new StoreException(CONFIGURATION);
        boolean local = LOOPBACK.contains(endpoint.getHost());
        if (local ? !keyEnv.isEmpty() : !KEY_ENV.matcher(keyEnv).matches())
            throw new StoreException(CONFIGURATION);
        inputUsdPerMillion = amount(inputUsdPerMillion, 6);
        outputUsdPerMillion = amount(outputUsdPerMillion, 6);
        budgetUsd = amount(budgetUsd, 12);
        callLimitUsd = amount(callLimitUsd, 12);
        if (!local && (inputUsdPerMillion.signum() == 0 || outputUsdPerMillion.signum() == 0))
            throw new StoreException(CONFIGURATION);
    }

    private static boolean validEndpoint(URI uri) {
        if (uri == null || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !CHAT_PATH.matcher(uri.getRawPath()).matches()) return false;
        if (LOOPBACK.contains(uri.getHost()))
            return "http".equals(uri.getScheme()) && uri.getPort() > 0 && uri.getPort() <= 65535;
        return "https".equals(uri.getScheme()) && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    private static BigDecimal amount(BigDecimal value, int decimals) {
        if (value == null || value.signum() < 0 || value.stripTrailingZeros().scale() > decimals)
            throw new StoreException(CONFIGURATION);
        return value.setScale(decimals);
    }

    public BigDecimal charge(long inputTokens, long outputTokens) {
        return charge(inputUsdPerMillion, outputUsdPerMillion, inputTokens, outputTokens);
    }

    BigDecimal reserveCost(long inputTokens, long outputTokens) {
        return charge(GptTariff.reserveInput(this), outputUsdPerMillion, inputTokens, outputTokens);
    }

    public BigDecimal settledCost(Usage usage) {
        return GptTariff.settle(name,inputUsdPerMillion,outputUsdPerMillion,usage);
    }

    static BigDecimal charge(BigDecimal inputRate, BigDecimal outputRate, long input, long output) {
        if (input < 0 || input > Integer.MAX_VALUE || output < 0 || output > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Invalid ATD token count");
        return inputRate.multiply(BigDecimal.valueOf(input))
                .add(outputRate.multiply(BigDecimal.valueOf(output))).movePointLeft(6);
    }

    /** 日常 GPT 与临时对照分别校验，不复用测试 PIN 或测试额度。 */
    public boolean dailyGpt() {
        return GptTariff.accepts(this)
                && endpoint.toASCIIString().equals("http://127.0.0.1:8790/v1/chat/completions")
                && keyEnv.isEmpty() && disableThinking && timeoutMs==18000 && maxOutputTokens==192
                && budgetUsd.compareTo(new BigDecimal("50"))==0;
    }

    public String apiKey() { return credential(System.getenv()); }

    String credential(Map<String, String> environment) {
        String gateway=environment.getOrDefault("MJSIP_ATD_GATEWAY_PORT","0");
        String mode=environment.getOrDefault("MJSIP_ATD_GATEWAY_MODE","");
        if (!mode.isEmpty() || name.equals("mjsip_daily_gpt") || name.equals("mjsip_eval_gpt")) {
            boolean evaluation=name.equals("mjsip_eval_gpt");
            if (!(evaluation?"eval-gpt":"daily-gpt").equals(mode) || !dailyGpt() || !"8790".equals(gateway)
                    || evaluation && !environment.getOrDefault("MJSIP_ATD_EVAL_PIN","").matches("[a-f0-9]{64}")
                    || !"openai".equals(environment.get("MJSIP_ATD_GATEWAY_PROVIDER"))
                    || !environment.getOrDefault("MJSIP_ATD_TEST_PIN","").isEmpty()
                    || !environment.getOrDefault("MJSIP_ATD_PROBE_CHANNEL","").isEmpty())
                throw new StoreException(CONFIGURATION);
            return "";
        }
        if (!gateway.equals("0")) {
            boolean local="qwen-phone".equals(environment.getOrDefault("MJSIP_ATD_GATEWAY_PROVIDER","qwen-phone"));
            boolean compare="openai".equals(environment.get("MJSIP_ATD_GATEWAY_PROVIDER"));
            if (!gateway.matches("[1-9][0-9]{3,4}") || Integer.parseInt(gateway)<1024
                    || !endpoint.toASCIIString().equals("http://127.0.0.1:"+gateway+"/v1/chat/completions")
                    || !local && !compare || !keyEnv.isEmpty() || maxOutputTokens>192
                    || local && (inputUsdPerMillion.signum()!=0 || outputUsdPerMillion.signum()!=0 || disableThinking)
                    || compare && (inputUsdPerMillion.signum()<=0 || outputUsdPerMillion.signum()<=0
                        || !disableThinking || !environment.getOrDefault("MJSIP_ATD_TEST_PIN","").matches("[0-9a-f]{64}")))
                throw new StoreException(CONFIGURATION);
            return "";
        }
        if (LOOPBACK.contains(endpoint.getHost())) {
            if (!"true".equals(environment.get("MJSIP_ATD_ALLOW_LOCAL_LLM")))
                throw new StoreException(CONFIGURATION);
            return "";
        }
        if (!endpoint.getHost().equalsIgnoreCase(environment.get("MJSIP_ATD_LLM_HOST"))
                || !keyEnv.equals(environment.get("MJSIP_ATD_LLM_KEY_ENV")))
            throw new StoreException(CONFIGURATION);
        String value = switch (environment.getOrDefault("MJSIP_ATD_LLM_KEY_SOURCE","env")) {
            case "env" -> environment.get(keyEnv);
            case "stdin" -> CredentialInput.readOnce(keyEnv);
            default -> throw new StoreException(CONFIGURATION);
        };
        if (value == null || value.isBlank() || value.chars().anyMatch(c -> c <= 32 || c >= 127))
            throw new StoreException(CONFIGURATION);
        return value;
    }

    @Override public String toString() { return "ModelProfile[name=" + name + ", version=" + version + "]"; }
}
