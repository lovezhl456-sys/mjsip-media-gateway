package com.remond.speechgateway.sip;

/** SDP offer 超出网关首版单路 G.711 媒体边界。 */
public final class SdpParseException extends Exception {

    private static final long serialVersionUID = 1L;

    public SdpParseException(String message) {
        super(message);
    }
}
