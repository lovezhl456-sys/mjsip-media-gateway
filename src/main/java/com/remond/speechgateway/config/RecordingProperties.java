package com.remond.speechgateway.config;

import java.nio.file.Path;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties("gateway.recording")
public record RecordingProperties(Path directory, Set<String> sessionIds, boolean browserRequests) {
    public RecordingProperties(Path directory, Set<String> sessionIds) {
        this(directory,sessionIds,false);
    }
    @ConstructorBinding
    public RecordingProperties {
        sessionIds = sessionIds == null ? Set.of() : Set.copyOf(sessionIds);
        if ((browserRequests || !sessionIds.isEmpty()) && directory == null) {
            throw new IllegalArgumentException("gateway.recording.directory is required for recording");
        }
        if (sessionIds.stream().anyMatch(id -> !id.matches("probe-[a-f0-9]{32}"))) {
            throw new IllegalArgumentException("Recording requires exact probe session IDs");
        }
    }
}
