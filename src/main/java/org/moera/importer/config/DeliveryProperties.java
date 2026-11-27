package org.moera.importer.config;

import java.time.Duration;
import jakarta.annotation.PostConstruct;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component
@ConfigurationProperties("moera.delivery")
public class DeliveryProperties {

    private Duration deletionWindow = Duration.ofHours(24);

    public Duration getDeletionWindow() {
        return deletionWindow;
    }

    public void setDeletionWindow(Duration deletionWindow) {
        this.deletionWindow = deletionWindow;
    }

    @PostConstruct
    void validate() {
        if (deletionWindow == null || deletionWindow.isNegative()) {
            throw new IllegalStateException("The deletion window must be non-negative");
        }
    }

}
