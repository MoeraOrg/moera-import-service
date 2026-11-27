package org.moera.importer.moera;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public record CreatedPosting(String postingId, Instant createdAt, Map<String, String> storyIds) {

    public CreatedPosting {
        Objects.requireNonNull(postingId, "postingId");
        Objects.requireNonNull(createdAt, "createdAt");
        storyIds = Collections.unmodifiableMap(new LinkedHashMap<>(
            Objects.requireNonNull(storyIds, "storyIds")
        ));
    }

}
