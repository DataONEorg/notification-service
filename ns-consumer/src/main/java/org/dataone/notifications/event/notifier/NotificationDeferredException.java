package org.dataone.notifications.event.notifier;

import java.time.Instant;
import java.util.Objects;

/**
 * Indicates that notification delivery should be retried no earlier than the specified time.
 */
public class NotificationDeferredException extends Exception {
    private final Instant retryAt;

    public NotificationDeferredException(String message, Instant retryAt) {
        super(message);
        this.retryAt = Objects.requireNonNull(retryAt);
    }

    public Instant retryAt() {
        return retryAt;
    }
}
