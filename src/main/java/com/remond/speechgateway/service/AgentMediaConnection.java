package com.remond.speechgateway.service;

import com.remond.speechgateway.protocol.AudioFrame;
import com.remond.speechgateway.protocol.ControlEvent;

/** Session callbacks must return without waiting for transport I/O. */
public interface AgentMediaConnection {

    void sendAudio(AudioFrame frame);

    void sendControl(ControlEvent event);

    void close(String reason);
}
