package com.remond.speechgateway.provider.atd.store;

import java.math.BigDecimal;

/** 日常电话可以换型号，评测只认原快照。计价单位为美元 / 百万 token。 */
enum GptTariff {
    MINI("gpt-5.4-mini-2026-03-17", "0.75", "4.50", "0.75", "0.75"),
    LUNA("gpt-6-luna", "0.10", "0.50", "0.01", "0.125");

    static final String DAILY = "mjsip_daily_gpt";
    static final String EVALUATION = "mjsip_eval_gpt";
    final String model;
    private final BigDecimal input, output, read, write;

    GptTariff(String model, String input, String output, String read, String write) {
        this.model = model;
        this.input = new BigDecimal(input);
        this.output = new BigDecimal(output);
        this.read = new BigDecimal(read);
        this.write = new BigDecimal(write);
    }

    private boolean matches(BigDecimal in, BigDecimal out) {
        return input.compareTo(in) == 0 && output.compareTo(out) == 0;
    }

    static boolean accepts(ModelProfile p) {
        for (var tariff : values()) {
            if (!tariff.model.equals(p.model()) || !tariff.matches(p.inputUsdPerMillion(),p.outputUsdPerMillion()))
                continue;
            if (DAILY.equals(p.name())) return p.callLimitUsd().signum() == 0;
            return tariff == MINI && EVALUATION.equals(p.name()) && p.version() == 1
                    && p.callLimitUsd().compareTo(new BigDecimal("0.05")) == 0;
        }
        return false;
    }

    static BigDecimal reserveInput(ModelProfile p) {
        return DAILY.equals(p.name()) && LUNA.model.equals(p.model()) ? LUNA.write : p.inputUsdPerMillion();
    }

    // 结算使用请求预占时的名称与费率，不能读取此时已切换的工作流。
    static BigDecimal settle(String profile, BigDecimal in, BigDecimal out, Usage usage) {
        if (!DAILY.equals(profile) || !LUNA.matches(in,out))
            return ModelProfile.charge(in,out,usage.inputTokens(),usage.outputTokens());
        long ordinary = usage.inputTokens() - usage.cachedTokens() - usage.cacheWrites();
        return ModelProfile.charge(in,out,ordinary,usage.outputTokens())
                .add(ModelProfile.charge(LUNA.read,LUNA.write,usage.cachedTokens(),usage.cacheWrites()));
    }
}
