package com.remond.speechgateway.llm;

import java.io.IOException;

/** 只提供上游 HTTP 状态。响应体、地址、请求头和用户输入均不得进入异常。 */
public final class ModelHttpException extends IOException {
    private static final long serialVersionUID = 1L;
    private final int status;

    public ModelHttpException(int status) {
        super("模型接口 HTTP " + status);
        this.status=status;
    }

    public int status() { return status; }
}
