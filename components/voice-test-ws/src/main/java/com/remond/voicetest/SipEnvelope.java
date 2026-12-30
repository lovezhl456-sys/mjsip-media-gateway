package com.remond.voicetest;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import org.mjsip.sip.message.SipMessage;

/** 一条 WS 文本恰好一条 SIP 消息。只受理固定域的单对话拨测，不支持外线、路由集和鉴权转发。 */
record SipEnvelope(String method, String uri, String id, long seq, String branch,
                   String via, String from, String fromTag, String to, String toTag,
                   String body, String contentType, int status) {
    private static final String REQUEST = "[A-Z]{2,16} sip:[0-9]{1,20}@voice\\.invalid SIP/2\\.0";
    private static final String RESPONSE = "SIP/2\\.0 [2-6][0-9]{2} [ -~]+";
    private static final String TOKEN = "[a-zA-Z0-9._+@-]{1,128}";

    static SipEnvelope parse(String raw) {
        int end = raw.indexOf("\r\n\r\n");
        if (raw.length() > 8192 || end < 0) throw new IllegalArgumentException("SIP message");
        String body = raw.substring(end + 4);
        String[] lines = raw.substring(0, end).split("\r\n");
        boolean request = lines[0].matches(REQUEST);
        if (!request && !lines[0].matches(RESPONSE)) throw new IllegalArgumentException("SIP start");
        var seen = new HashSet<String>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (!line.matches("[A-Za-z-]+: [ -~]{1,512}")) throw new IllegalArgumentException("SIP header");
            var name = line.substring(0, line.indexOf(':')).toLowerCase(java.util.Locale.ROOT);
            if (name.length() < 2 || !seen.add(name)) throw new IllegalArgumentException("duplicate or compact header");
        }
        if (!seen.containsAll(java.util.List.of("via", "from", "to", "call-id", "cseq", "content-length")))
            throw new IllegalArgumentException("incomplete SIP transaction");
        var sip = new SipMessage(raw);
        if (!Integer.toString(body.getBytes(StandardCharsets.UTF_8).length)
                .equals(sip.getHeader("Content-Length").getValue().trim())) {
            throw new IllegalArgumentException("SIP body length");
        }
        var cseq = sip.getCSeqHeader();
        String method = cseq.getMethod();
        String id = sip.getCallIdHeader().getCallId();
        String branch = sip.getViaHeader().getBranch();
        String fromTag = sip.getFromHeader().getTag();
        if ((request && !method.equals(sip.getRequestLine().getMethod()))
                || (!"INVITE".equals(method) && !body.isEmpty())
                || cseq.getSequenceNumber() < 1 || cseq.getSequenceNumber() > Integer.MAX_VALUE
                || !id.matches(TOKEN) || fromTag == null || !fromTag.matches(TOKEN)
                || !sip.getViaHeader().getValue().startsWith("SIP/2.0/WS ")
                || branch == null || !branch.matches("z9hG4bK[a-zA-Z0-9._-]{1,90}")) {
            throw new IllegalArgumentException("SIP transaction");
        }
        return new SipEnvelope(method, request ? lines[0].split(" ")[1] : "", id, cseq.getSequenceNumber(),
                branch, sip.getViaHeader().getValue(), sip.getFromHeader().getValue(), fromTag,
                sip.getToHeader().getValue(), sip.getToHeader().getTag(), body,
                sip.hasContentTypeHeader() ? sip.getBodyType() : "",
                request ? 0 : Integer.parseInt(lines[0].substring(8, 11)));
    }

    String number() { return uri.substring(4, uri.indexOf('@')); }

    String reply(int code, String tag, String sdp, String journal) {
        String reason = switch (code) {
            case 100 -> "Trying";
            case 200 -> "OK";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 415 -> "Unsupported Media Type";
            case 481 -> "Call/Transaction Does Not Exist";
            case 486 -> "Busy Here";
            case 487 -> "Request Terminated";
            case 488 -> "Not Acceptable Here";
            default -> "Service Unavailable";
        };
        return "SIP/2.0 " + code + " " + reason + "\r\nVia: " + via + "\r\nFrom: " + from
                + "\r\nTo: " + to + (toTag == null && !tag.isEmpty() ? ";tag=" + tag : "")
                + "\r\nCall-ID: " + id + "\r\nCSeq: " + seq + " " + method
                + "\r\nAllow: INVITE, ACK, BYE, OPTIONS, CANCEL\r\n"
                + (sdp.isEmpty() ? "" : "Contact: <" + uri + ">\r\nContent-Type: application/sdp\r\n")
                + (journal.isEmpty() ? "" : "X-Voice-Journal: " + journal + "\r\n")
                + "Content-Length: " + sdp.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + sdp;
    }

    String bye(String tag, String remoteBranch) {
        return "BYE sip:browser@voice.invalid SIP/2.0\r\nVia: SIP/2.0/WS voice.invalid;branch=" + remoteBranch
                + "\r\nFrom: " + to + ";tag=" + tag + "\r\nTo: " + from + "\r\nCall-ID: " + id
                + "\r\nCSeq: 1 BYE\r\nMax-Forwards: 1\r\nContent-Length: 0\r\n\r\n";
    }
}
