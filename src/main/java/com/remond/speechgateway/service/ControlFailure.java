package com.remond.speechgateway.service;

import java.util.Locale;

/** 已进入控制流程的内部错误。调用者用结果判断是否还能操作，不靠底层异常类型推断状态。 */
public final class ControlFailure extends RuntimeException {
    enum Step { ENTER, CHECK, ADVANCE, SUSPEND, RESUME, LEAVE, PAUSE, REPLACE, INPUT, OUTPUT, PUMP, BIND }
    enum Recovery { UNCHANGED, RESTORED, ENDING, SUPERSEDED }
    private final Step step;
    private final Recovery outcome;

    ControlFailure(Step step, Recovery outcome, Throwable failure) {
        super("media control failed", failure);
        this.step = step;
        this.outcome = outcome;
    }

    public String step() { return step.name().toLowerCase(Locale.ROOT); }
    public String recovery() { return outcome.name().toLowerCase(Locale.ROOT); }
    public boolean restored() { return outcome == Recovery.RESTORED; }
    public boolean ending() { return outcome == Recovery.ENDING; }
}
