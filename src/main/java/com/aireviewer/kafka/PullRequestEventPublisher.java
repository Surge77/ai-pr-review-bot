package com.aireviewer.kafka;

import com.aireviewer.model.PullRequestEvent;

/**
 * Publishes validated pull-request events onto the review pipeline. Abstracted
 * from the transport so the webhook layer can be unit-tested without Kafka.
 */
public interface PullRequestEventPublisher {

    /**
     * Publishes the event to the review-requested topic, keyed by PR so that
     * events for the same PR preserve ordering on a single partition. Returns only
     * once the event is stored.
     *
     * @param event the validated pull-request event to publish
     * @throws EventPublishException if storing the event was not confirmed in time
     */
    void publish(PullRequestEvent event);
}
