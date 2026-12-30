package com.remond.speechgateway.provider.atd.control;

import com.remond.speechgateway.llm.ModelHttpException;
import com.remond.speechgateway.provider.atd.store.StoreException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import javax.net.ssl.SSLException;

/** 能终止本通服务的固定分类。日志、观测与后端状态都不能透传上游错误正文。 */
public enum CallFailure {
    BUDGET("atd_budget"), CALL_LIMIT("atd_call_limit"), DISABLED("atd_disabled"),
    STALE_PROFILE("atd_stale_profile"), DATABASE("atd_database"),
    CONFIGURATION("atd_configuration"), SETTLEMENT("atd_settlement"),
    INFERENCE("atd_inference"), MODEL_CONNECTION("atd_model_connection"),
    MODEL_AUTH("atd_model_auth"), MODEL_REQUEST("atd_model_request"),
    MODEL_UNAVAILABLE("atd_model_unavailable");

    private final String code;
    CallFailure(String code) { this.code=code; }
    public String code() { return code; }

    public static CallFailure known(String code) {
        for (var failure:values()) if (failure.code.equals(code)) return failure;
        return null;
    }

    static CallFailure store(StoreException failure) {
        return switch (failure.reason()) {
            case CONFIGURATION -> CONFIGURATION;
            case DISABLED -> DISABLED;
            case STALE_PROFILE -> STALE_PROFILE;
            case BUDGET -> BUDGET;
            case CALL_LIMIT -> CALL_LIMIT;
            case DATABASE -> DATABASE;
            case DUPLICATE_REQUEST, SETTLEMENT_CONFLICT, RESERVATION_MISMATCH -> SETTLEMENT;
        };
    }

    // 临时错误只结束本轮。由来电人重新提问，绝不在后台重发收费请求。
    static CallFailure provider(Exception failure) {
        if (failure instanceof ModelHttpException http) {
            return switch (http.status()) {
                case 401, 403 -> MODEL_AUTH;
                case 400, 404, 405, 415, 422 -> MODEL_REQUEST;
                default -> null;
            };
        }
        if (failure instanceof UnknownHostException || failure instanceof ConnectException
                || failure instanceof NoRouteToHostException || failure instanceof SSLException)
            return MODEL_CONNECTION;
        return null;
    }
}
