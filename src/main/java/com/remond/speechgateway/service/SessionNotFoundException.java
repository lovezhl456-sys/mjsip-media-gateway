package com.remond.speechgateway.service;

public class SessionNotFoundException extends RuntimeException {

    public SessionNotFoundException(String id) {
        super("session 不存在: " + id);
    }
}
