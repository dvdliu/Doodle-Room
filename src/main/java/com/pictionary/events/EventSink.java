package com.pictionary.events;

import com.google.gson.JsonObject;

/**
 * Where game events go for analytics. The game room decides what to report and calls this.
 * Implementations must never block or throw, since they are called from inside the game's
 * synchronized code and a slow analytics pipeline must never slow down a game.
 */
public interface EventSink extends AutoCloseable {

    /**
     * Reports one event.
     *
     * @param type     an event type from the pipeline's schema, like "GUESS"
     * @param roomCode the room the event happened in
     * @param payload  type specific fields. The sink adds the envelope around it.
     */
    void publish(String type, String roomCode, JsonObject payload);

    @Override
    default void close() {
    }

    /** A sink that drops everything. Used when the analytics pipeline is not configured. */
    EventSink NONE = (type, roomCode, payload) -> { };

    /**
     * Builds the sink from the environment. When MINISTREAM_INGEST_URL is set, events are
     * POSTed there. Otherwise nothing is published and the game runs exactly as before.
     */
    static EventSink fromEnvironment() {
        String url = System.getenv("MINISTREAM_INGEST_URL");
        if (url == null || url.isBlank()) {
            return NONE;
        }
        return HttpEventPublisher.start(url.trim());
    }
}
