package com.remond.speechgateway.sip;

import com.remond.speechgateway.diagnostics.signal.CallTrace;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.mjsip.sip.message.SipMessage;

/** 单个已连接的回环 UDP 对端。只在所属呼叫线程上收发，拒绝重定向及跨对话消息。 */
class LoopbackDialog {
    static long now() { return System.nanoTime() / 1_000_000; }
    CallTrace.Leg trace = CallTrace.Leg.OFF;
    final DatagramSocket socket;
    final String call;
    final String branch;
    final String uri;
    final String caller;
    final String via;
    final DatagramPacket input = new DatagramPacket(new byte[8192], 8192);
    String remoteTag;
    String ack;

    LoopbackDialog(DatagramSocket socket, String number, int port) {
        this(socket,number,port,null);
    }

    LoopbackDialog(DatagramSocket socket, String number, int port, PeerBinding saved) {
        this.call = saved == null ? UUID.randomUUID().toString() : saved.call();
        this.branch = saved == null ? "z9hG4bK" + UUID.randomUUID() : saved.branch();
        this.remoteTag = saved == null ? null : saved.tag();
        this.socket = socket;
        this.uri = "sip:" + number + "@127.0.0.1:" + port;
        this.caller = "<sip:direct@127.0.0.1:" + socket.getLocalPort() + ">";
        this.via = "SIP/2.0/UDP 127.0.0.1:" + socket.getLocalPort() + ";rport;branch=";
    }

    String request(String method, String suffix, String body) {
        String tag = remoteTag == null || method.equals("CANCEL") ? "" : ";tag=" + remoteTag;
        return method + " " + uri + " SIP/2.0\r\nVia: " + via + branch + suffix
                + "\r\nFrom: " + caller + ";tag=" + call + "\r\nTo: <" + uri + ">" + tag
                + "\r\nCall-ID: " + call + "\r\nCSeq: " + (method.equals("BYE") ? 2 : 1) + " " + method
                + "\r\nMax-Forwards: 1\r\nContact: " + caller + "\r\n"
                + (body.isEmpty() ? "" : "Content-Type: application/sdp\r\n")
                + "Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n\r\n" + body;
    }

    void send(String data) throws IOException {
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        socket.send(new DatagramPacket(bytes, bytes.length));
        trace.text("out",data);
    }

    SipMessage receive() throws IOException {
        try {
            input.setLength(input.getData().length);
            socket.receive(input);
            var m = new SipMessage(new String(input.getData(), 0, input.getLength(), StandardCharsets.UTF_8));
            if (!call.equals(m.getCallIdHeader().getCallId())) return null;
            trace.signal("in",m);
            if (m.isResponse()) {
                if (!call.equals(m.getFromHeader().getTag())) return null;
                if (m.getCSeqHeader().getMethod().equals("INVITE") && m.getCSeqHeader().getSequenceNumber() == 1
                        && branch.equals(m.getViaHeader().getBranch())) return m;
                if (m.getCSeqHeader().getMethod().equals("BYE") && m.getCSeqHeader().getSequenceNumber() == 2
                        && (branch + "-bye").equals(m.getViaHeader().getBranch())) return m;
            } else if (m.isRequest() && m.getRequestLine().getMethod().equals("BYE")
                    && m.getCSeqHeader().getMethod().equals("BYE") && call.equals(m.getToHeader().getTag())
                    && remoteTag != null && remoteTag.equals(m.getFromHeader().getTag())) {
                return m;
            }
        } catch (SocketTimeoutException | RuntimeException ignored) {
            // 无关报文不能延长事务寿命。
        }
        return null;
    }


    record Reply(SipMessage answer, String failure) {}

    Reply invite(String body, String extraHeaders, BooleanSupplier cancelled, int timeout) throws IOException {
        String invite = request("INVITE", "", body).replace("\r\nMax-Forwards:", "\r\n" + extraHeaders + "Max-Forwards:");
        long next = 0, interval = 500, deadline = now() + timeout;
        boolean provisional = false, stopping = false;
        while (true) {
            if (!stopping && (cancelled.getAsBoolean() || now() >= deadline)) {
                if (!provisional) return new Reply(null, "no_response");
                send(request("CANCEL", "", ""));
                stopping = true;
                deadline = now() + 1200;
            }
            if (stopping && now() >= deadline) return new Reply(null, "cancelled");
            if (!provisional && now() >= next) {
                send(invite);
                next = now() + interval;
                interval = Math.min(2000, interval * 2);
            }
            var m = receive();
            if (m == null || !m.isResponse() || !"INVITE".equals(m.getCSeqHeader().getMethod())) continue;
            int code = m.getStatusLine().getCode();
            if (code < 200) {
                provisional = true;
                continue;
            }
            remoteTag = m.getToHeader().getTag();
            if (remoteTag == null || !remoteTag.matches("[A-Za-z0-9_.+-]{1,128}")) return new Reply(null, "invalid_tag");
            if (code >= 300) {
                send(request("ACK", "", ""));
                return new Reply(null, "sip_" + code);
            }
            return new Reply(m, stopping ? "cancelled" : null);
        }
    }

    void acceptBye(SipMessage incoming) throws IOException {
        send("SIP/2.0 200 OK\r\nVia: " + incoming.getViaHeader().getValue()
                + "\r\nFrom: " + incoming.getFromHeader().getValue()
                + "\r\nTo: " + incoming.getToHeader().getValue() + "\r\nCall-ID: " + call
                + "\r\nCSeq: " + incoming.getCSeqHeader().getValue() + "\r\nContent-Length: 0\r\n\r\n");
    }

    void repeatAck(SipMessage m) throws IOException {
        if (m.isResponse() && "INVITE".equals(m.getCSeqHeader().getMethod())
                && remoteTag.equals(m.getToHeader().getTag()) && m.getStatusLine().getCode() / 100 == 2) send(ack);
    }

    void hangup() throws IOException {
        if (ack == null) {
            ack = request("ACK", "-ack", "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\n"
                    + "c=IN IP4 127.0.0.1\r\nt=0 0\r\nm=audio 0 RTP/AVP 0\r\na=inactive\r\n");
            send(ack);
        }
        String bye = request("BYE", "-bye", "");
        for (int attempt = 0; attempt < 2; attempt++) {
            send(bye);
            long until = now() + 500;
            while (now() < until) {
                var m = receive();
                if (m == null) continue;
                if (m.isResponse() && "BYE".equals(m.getCSeqHeader().getMethod())
                        && m.getStatusLine().getCode() >= 200) return;
                repeatAck(m);
            }
        }
    }
}
