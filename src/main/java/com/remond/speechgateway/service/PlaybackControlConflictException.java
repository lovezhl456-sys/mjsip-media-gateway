package com.remond.speechgateway.service;

public final class PlaybackControlConflictException extends IllegalStateException {

    public PlaybackControlConflictException(String code) {
        super(code);
    }
}
