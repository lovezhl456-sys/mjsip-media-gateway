package com.remond.speechgateway.operations;

import com.remond.speechgateway.service.GatewaySession;

/** HTTP 参数通过校验后才生成动作。目标、时限与幂等键由命令外层持有。 */
sealed interface ControlAction {
    enum Simple implements ControlAction { HOLD, RESUME, TRANSFER, BRIDGE }
    record Play(String clip, GatewaySession.PlayMode mode) implements ControlAction {}
    record ChangePlay(String id, GatewaySession.PlayChange operation) implements ControlAction {}
    record Mute(GatewaySession.Direction direction, boolean muted) implements ControlAction {}
    record CancelTransfer(String attempt) implements ControlAction {}
    record ReleaseSeat(String bridge) implements ControlAction {}
    record ResumeBoth(String bridge) implements ControlAction {}
    record Hangup(Scope scope) implements ControlAction {}
    enum Scope { LEG, ALL }
}
