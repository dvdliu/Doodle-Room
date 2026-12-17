package com.pictionary.events;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Sends game events to the mini-stream ingest gateway over HTTP.
 *
 * {@link #publish} only wraps the event in its envelope and puts it on a bounded queue, so the
 * game thread never waits on the network. A background thread takes up to {@code maxBatch}
 * events at a time and POSTs them as one JSON array.
 *
 * What happens to a batch depends on the gateway's answer.
 * <ul>
 *   <li>200 means it was stored. Any events the gateway rejected are already in its dead letter
 *       topic, so they are only logged here.</li>
 *   <li>A network error or a 5xx means the gateway or broker is down. The same batch is retried
 *       with growing backoff until it gets through. Every event keeps its id, so a retry that
 *       repeats events is harmless because the pipeline drops repeats.</li>
 *   <li>Any other 4xx means the batch itself is wrong and resending it will not help, so it is
 *       logged and dropped.</li>
 * </ul>
 *
 * If the queue fills up during a long outage, new events are dropped and counted. Losing some
 * analytics is better than using unbounded memory or stalling the game.
 */
public final class HttpEventPublisher implements EventSink {

    private static final Logger log = LoggerFactory.getLogger(HttpEventPublisher.class);

    /**
     * @param queueCapacity events held in memory while waiting to send
     * @param maxBatch      most events in one POST
     * @param lingerMs      how long to wait for more events before sending a partial batch
     * @param minBackoffMs  first retry delay after a failure
     * @param maxBackoffMs  retry delay cap
     */
    public record Config(int queueCapacity, int maxBatch, long lingerMs, long minBackoffMs, long maxBackoffMs) {
        public static Config defaults() {
            return new Config(20_000, 200, 250, 500, 30_000);
        }
    }

    static final String SOURCE = "doodle-room";

    private final URI endpoint;
    private final Config config;
    private final HttpClient http;
    private final BlockingQueue<JsonObject> queue;
    private final Thread sender;
    private volatile boolean closing;

    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();

    private HttpEventPublisher(URI endpoint, Config config) {
        this.endpoint = endpoint;
        this.config = config;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        this.queue = new ArrayBlockingQueue<>(config.queueCapacity());
        this.sender = new Thread(this::sendLoop, "event-publisher");
        this.sender.setDaemon(true);
    }

    public static HttpEventPublisher start(String url) {
        return start(url, Config.defaults());
    }

    public static HttpEventPublisher start(String url, Config config) {
        HttpEventPublisher publisher = new HttpEventPublisher(URI.create(url), config);
        publisher.sender.start();
        log.info("Publishing game events to {}", url);
        return publisher;
    }

    @Override
    public void publish(String type, String roomCode, JsonObject payload) {
        JsonObject event = new JsonObject();
        event.addProperty("eventId", UUID.randomUUID().toString());
        event.addProperty("source", SOURCE);
        event.addProperty("type", type);
        event.addProperty("roomCode", roomCode);
        event.addProperty("eventTime", System.currentTimeMillis());
        event.add("payload", payload == null ? new JsonObject() : payload);
        if (closing || !queue.offer(event)) {
            long n = dropped.incrementAndGet();
            // Log the first drop and then every 1000th, so an outage does not flood the log.
            if (n == 1 || n % 1000 == 0) {
                log.warn("Event queue is full, dropped {} events so far", n);
            }
        }
    }

    private void sendLoop() {
        long backoff = config.minBackoffMs();
        List<JsonObject> batch = new ArrayList<>();
        while (true) {
            try {
                if (batch.isEmpty()) {
                    if (!fillBatch(batch)) {
                        return; // closing and nothing left
                    }
                }
                Outcome outcome = post(batch);
                if (outcome == Outcome.RETRY) {
                    if (closing) {
                        log.warn("Giving up on {} events at shutdown since the gateway is unreachable", batch.size());
                        return;
                    }
                    Thread.sleep(backoff);
                    backoff = Math.min(backoff * 2, config.maxBackoffMs());
                    continue;
                }
                backoff = config.minBackoffMs();
                batch.clear();
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /**
     * Waits for at least one event, then keeps taking events until the batch is full or the
     * linger time passes. Returns false when closing and the queue is empty.
     *
     * Every wait is at most WAIT_SLICE_MS, so a close in the middle of a long linger is noticed
     * quickly and the batch goes out right away instead of after the linger.
     */
    private boolean fillBatch(List<JsonObject> batch) throws InterruptedException {
        JsonObject first = null;
        while (first == null) {
            if (closing && queue.isEmpty()) {
                return false;
            }
            first = queue.poll(WAIT_SLICE_MS, TimeUnit.MILLISECONDS);
        }
        batch.add(first);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.lingerMs());
        while (batch.size() < config.maxBatch()) {
            JsonObject next = queue.poll();
            if (next == null) {
                long remaining = deadline - System.nanoTime();
                if (closing || remaining <= 0) {
                    break;
                }
                next = queue.poll(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(WAIT_SLICE_MS)), TimeUnit.NANOSECONDS);
            }
            if (next != null) {
                batch.add(next);
            }
        }
        return true;
    }

    private static final long WAIT_SLICE_MS = 50;

    private enum Outcome { DONE, RETRY }

    private Outcome post(List<JsonObject> batch) throws InterruptedException {
        JsonArray body = new JsonArray();
        batch.forEach(body::add);
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            log.warn("Could not reach the ingest gateway, will retry {} events: {}", batch.size(), e.toString());
            return Outcome.RETRY;
        }

        int status = response.statusCode();
        if (status == 200) {
            sent.addAndGet(batch.size());
            logRejections(response.body());
            return Outcome.DONE;
        }
        if (status >= 500) {
            log.warn("Ingest gateway answered {}, will retry {} events", status, batch.size());
            return Outcome.RETRY;
        }
        dropped.addAndGet(batch.size());
        log.error("Ingest gateway refused a batch of {} events with {}: {}", batch.size(), status, response.body());
        return Outcome.DONE;
    }

    private void logRejections(String body) {
        try {
            JsonObject result = JsonParser.parseString(body).getAsJsonObject();
            int count = result.has("rejected") ? result.get("rejected").getAsInt() : 0;
            if (count > 0) {
                rejected.addAndGet(count);
                JsonElement first = result.getAsJsonArray("errors").get(0);
                log.warn("Ingest gateway rejected {} events, first reason: {}", count,
                        first.getAsJsonObject().get("reason").getAsString());
            }
        } catch (RuntimeException e) {
            log.warn("Could not read the ingest gateway's response: {}", body);
        }
    }

    public long sentCount() {
        return sent.get();
    }

    public long droppedCount() {
        return dropped.get();
    }

    public long rejectedCount() {
        return rejected.get();
    }

    /** Stops taking events and gives the sender up to 5 seconds to send what is queued. */
    @Override
    public void close() {
        closing = true;
        try {
            sender.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (sender.isAlive()) {
            sender.interrupt();
        }
        log.info("Event publisher stopped. sent={} rejected={} dropped={} unsent={}",
                sent.get(), rejected.get(), dropped.get(), queue.size());
    }
}
