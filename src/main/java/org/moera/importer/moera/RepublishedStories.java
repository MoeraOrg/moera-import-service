package org.moera.importer.moera;

import java.time.Instant;
import java.util.Map;

public record RepublishedStories(Map<String, String> storyIds, Instant createdAt) {

    public RepublishedStories {
        storyIds = Map.copyOf(storyIds);
        if (storyIds.isEmpty() != (createdAt == null)) {
            throw new IllegalArgumentException("Discovered stories must have a creation time");
        }
    }

}
