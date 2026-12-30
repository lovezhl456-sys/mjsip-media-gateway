package com.remond.speechgateway.protocol;

public record InterruptEvent(long generation, String reason) implements ControlEvent {
}
