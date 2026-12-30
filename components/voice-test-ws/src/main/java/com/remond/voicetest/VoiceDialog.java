package com.remond.voicetest;

import java.util.UUID;

/** 单对话 UAS。上层把信令、就绪和超时事件串行送入，模型初始化不占用收包线程。 */
public final class VoiceDialog {
    public enum State { IDLE, PREPARING, WAIT_ACK, ACTIVE, HANGING_UP, ENDED }

    public interface Host {
        /** 返回 0 表示已经受理，稍后通过 ready 或 reject 完成。 */
        int prepare(String number, String callId, MediaOffer offer);
        void send(String text);
        void answered();
        void release(String reason);
    }

    private final Host host;
    private final String tag = UUID.randomUUID().toString();
    private final String byeBranch = "z9hG4bK" + UUID.randomUUID();
    private State state = State.IDLE;
    private SipEnvelope invite;
    private String latest;
    private long byeSeq;
    private boolean released;

    public VoiceDialog(Host host) { this.host = host; }
    public State state() { return state; }

    public void receive(String message) {
        var r = SipEnvelope.parse(message);
        if (r.status() != 0) {
            if (state == State.HANGING_UP && "BYE".equals(r.method()) && r.seq() == 1
                    && r.branch().equals(byeBranch) && invite.id().equals(r.id())
                    && tag.equals(r.fromTag()) && invite.fromTag().equals(r.toTag())) {
                state = State.ENDED;
            }
            return;
        }
        boolean matches = invite != null && invite.id().equals(r.id()) && invite.fromTag().equals(r.fromTag())
                && invite.uri().equals(r.uri());
        boolean sameTransaction = matches && invite.seq() == r.seq() && invite.branch().equals(r.branch());
        boolean inDialog = matches && tag.equals(r.toTag());
        switch (r.method()) {
            case "INVITE" -> {
                if (state == State.IDLE && r.toTag() == null) start(r);
                else if (sameTransaction && r.equals(invite)) host.send(latest);
                else reply(r, inDialog ? 488 : 486);
            }
            case "ACK" -> {
                if (state == State.WAIT_ACK && inDialog && invite.seq() == r.seq()) {
                    state = State.ACTIVE;
                    host.answered();
                }
            }
            case "CANCEL" -> {
                if (!sameTransaction || r.toTag() != null) reply(r, 481);
                else {
                    reply(r, 200);
                    // 已经发过 2xx 时由主叫完成 ACK / BYE，不能再发第二个最终应答。
                    if (state == State.PREPARING) reject(487);
                }
            }
            case "BYE" -> {
                if (inDialog && r.seq() > invite.seq() && (state == State.ACTIVE
                        || state == State.HANGING_UP || (state == State.ENDED && byeSeq == r.seq()))) {
                    byeSeq = r.seq();
                    reply(r, 200);
                    end("bye");
                } else reply(r, 481);
            }
            case "OPTIONS" -> reply(r, 200);
            default -> reply(r, 405);
        }
    }

    private void start(SipEnvelope r) {
        invite = r;
        state = State.PREPARING;
        if (!"application/sdp".equalsIgnoreCase(r.contentType())) {
            reject(415);
            return;
        }
        MediaOffer offer;
        try { offer = MediaOffer.parse(r.body()); }
        catch (IllegalArgumentException invalid) { reject(488); return; }
        latest = r.reply(100, "", "", "");
        host.send(latest);
        int refusal = host.prepare(r.number(), r.id(), offer);
        if (refusal != 0) reject(refusal);
    }

    public void ready(String sdp, String journalId) {
        if (state != State.PREPARING) return;
        latest = invite.reply(200, tag, sdp, journalId);
        state = State.WAIT_ACK;
        host.send(latest);
    }

    public void reject(int code) {
        if (state != State.PREPARING) return;
        latest = invite.reply(code, tag, "", "");
        host.send(latest);
        end(code == 487 ? "cancel" : "setup_failed");
    }

    public void hangup(String reason) {
        if (state == State.ACTIVE) {
            state = State.HANGING_UP;
            host.send(invite.bye(tag, byeBranch));
            release(reason);
        } else if (state != State.HANGING_UP) end(reason);
    }

    private void reply(SipEnvelope r, int code) { host.send(r.reply(code, tag, "", "")); }

    public void end(String reason) {
        state = State.ENDED;
        release(reason);
    }

    private void release(String reason) {
        if (!released) {
            released = true;
            host.release(reason);
        }
    }
}
