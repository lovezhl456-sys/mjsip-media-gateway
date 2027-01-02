package com.remond.speechgateway.service;

/** 同一个 REST 幂等键已有不同的媒体协商，或已归属信令会话。 */
public final class SessionConflictException extends IllegalStateException {
    public SessionConflictException() {
        super("session_parameters_conflict");
    }
}
