package com.remond.speechgateway.protocol;

public record ErrorEvent(String error) implements ControlEvent {
}
