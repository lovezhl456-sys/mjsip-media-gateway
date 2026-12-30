package com.remond.speechgateway.direct;

import java.io.IOException;

/** 每通已接听的人工对话只接受新进程的保留。主叫提交保留编号，票据只由存活的坐席对话领取。 */
final class SeatRearm {
    private final SeatPass passes;
    private String peer;
    private String ticket;
    private long deadline;
    private boolean delivered;
    private String failed;

    SeatRearm(SeatPass passes, String peer) {
        this.passes = passes;
        this.peer = peer;
    }

    synchronized boolean offer(String target, String confirmed, SeatPass.Reservation reservation, long now) {
        if (!SeatPass.validPair(target) || !target.equals(confirmed) || target.equals(peer)) return false;
        try {
            String next = passes.issue(target,reservation,now);
            cancel();
            peer = target;
            ticket = next;
            deadline = now + SeatPass.LIFETIME_MS;
            delivered = false;
            failed = null;
            return true;
        } catch (IOException unavailable) {
            return false;
        }
    }

    record Grant(String backupTicket, int partnerPort, String partnerInstance) {}

    synchronized Grant take(String confirmed, int port, long now) {
        if (ticket == null || delivered) return null;
        if (!peer.equals(confirmed) || now > deadline || now < deadline-SeatPass.LIFETIME_MS) {
            cancel();
            return null;
        }
        delivered = true;
        return new Grant(ticket,port,peer);
    }

    // 错批或建立失败时只撤销已交给本席、仍属于这一实例的补位票。
    synchronized void reject(String instance) {
        if (ticket == null || !delivered || !peer.equals(instance)) return;
        failed = peer;
        cancel();
    }

    synchronized String failedInstance() { return failed; }

    synchronized void expire(long now) {
        if (ticket != null && now > deadline) cancel();
    }

    synchronized void cancel() {
        passes.revoke(ticket);
        ticket = null;
    }
}
