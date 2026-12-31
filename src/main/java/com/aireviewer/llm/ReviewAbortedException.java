package com.aireviewer.llm;

/**
 * Thrown when a review is cut short from outside (application shutdown or an
 * exhausted time budget), as opposed to the LLM failing on a file. It must reach
 * the Kafka consumer, so the event is processed again rather than acknowledged.
 */
public class ReviewAbortedException extends RuntimeException {

    public ReviewAbortedException(String message, Throwable cause) {
        super(message, cause);
    }
}
