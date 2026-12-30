package com.remond.speechgateway.media;

public final class MediaTransportUnavailableException extends IllegalStateException {

    public MediaTransportUnavailableException() {
        this(null);
    }

    MediaTransportUnavailableException(Throwable cause) {
        super("Media Core UDP transport 尚未就绪", cause);
    }
}
