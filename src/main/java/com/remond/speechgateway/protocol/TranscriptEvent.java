package com.remond.speechgateway.protocol;

public record TranscriptEvent(String sessionId, long generation, String text) implements ControlEvent {}
