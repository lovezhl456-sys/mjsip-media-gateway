package com.remond.speechgateway.service;

public final class SessionSetupException extends RuntimeException {
    public SessionSetupException(String reason) {
        super(reason);
    }

    public String reason() {
        return getMessage();
    }
}
