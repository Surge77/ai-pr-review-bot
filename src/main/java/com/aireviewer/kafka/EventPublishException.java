package com.aireviewer.kafka;

/** Thrown when Kafka did not confirm that an event was stored. */
public class EventPublishException extends RuntimeException {

    public EventPublishException(String message, Throwable cause) {
        super(message, cause);
    }
}
