package com.pictionary.events;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs the publisher against a fake gateway that records what it receives and answers as told. */
class HttpEventPublisherTest {

    private HttpServer server;
    private final List<JsonArray> batches = new CopyOnWriteArrayList<>();
    /** Status codes to answer with, in order. After they run out, every answer is 200. */
    private final List<Integer> scriptedStatuses = new CopyOnWriteArrayList<>();
    private final AtomicInteger requests = new AtomicInteger();
    private String url;

    private static final HttpEventPublisher.Config FAST = new HttpEventPublisher.Config(100, 50, 20, 10, 50);

    @BeforeEach
    void startFakeGateway() throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/events", ex -> {
            requests.incrementAndGet();
            int status = scriptedStatuses.isEmpty() ? 200 : scriptedStatuses.remove(0);
            JsonArray batch = JsonParser.parseString(
                    new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonArray();
            String reply;
            if (status == 200) {
                batches.add(batch);
                reply = "{\"accepted\":" + batch.size() + ",\"rejected\":0,\"errors\":[]}";
            } else {
                reply = "{\"error\":\"scripted\"}";
            }
            byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        url = "http://localhost:" + server.getAddress().getPort() + "/v1/events";
    }

    @AfterEach
    void stopFakeGateway() {
        server.stop(0);
    }

    private int received() {
        return batches.stream().mapToInt(JsonArray::size).sum();
    }

    private void waitFor(int events) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (received() < events && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
    }

    private static JsonObject payload(int i) {
        JsonObject p = new JsonObject();
        p.addProperty("n", i);
        return p;
    }

    @Test
    void wrapsEventsInTheEnvelopeAndBatchesThem() throws Exception {
        HttpEventPublisher publisher = HttpEventPublisher.start(url, FAST);
        for (int i = 0; i < 120; i++) {
            publisher.publish("GUESS", "K3QX7", payload(i));
        }
        waitFor(120);
        publisher.close();

        assertEquals(120, received());
        assertTrue(batches.size() >= 3, "120 events with a max batch of 50 needs at least 3 posts");
        JsonObject first = batches.get(0).get(0).getAsJsonObject();
        assertEquals("doodle-room", first.get("source").getAsString());
        assertEquals("GUESS", first.get("type").getAsString());
        assertEquals("K3QX7", first.get("roomCode").getAsString());
        assertEquals(0, first.getAsJsonObject("payload").get("n").getAsInt());
        assertTrue(first.get("eventTime").getAsLong() > 0);
        assertEquals(36, first.get("eventId").getAsString().length());
        assertEquals(120, publisher.sentCount());
    }

    @Test
    void retriesTheSameBatchWhenTheGatewayIsDown() throws Exception {
        scriptedStatuses.addAll(List.of(503, 503, 500));
        HttpEventPublisher publisher = HttpEventPublisher.start(url, FAST);
        publisher.publish("GUESS", "K3QX7", payload(1));
        waitFor(1);
        publisher.close();

        assertEquals(4, requests.get(), "three failures and then a success");
        assertEquals(1, received());
        assertEquals(0, publisher.droppedCount());
    }

    @Test
    void dropsABatchTheGatewayRefuses() throws Exception {
        scriptedStatuses.add(400);
        HttpEventPublisher publisher = HttpEventPublisher.start(url, FAST);
        publisher.publish("GUESS", "K3QX7", payload(1));
        Thread.sleep(200);
        publisher.publish("GUESS", "K3QX7", payload(2));
        waitFor(1);
        publisher.close();

        assertEquals(2, requests.get(), "a 400 is not retried");
        assertEquals(1, received());
        assertEquals(2, batches.get(0).get(0).getAsJsonObject().getAsJsonObject("payload").get("n").getAsInt());
        assertEquals(1, publisher.droppedCount());
    }

    @Test
    void dropsNewEventsWhenTheQueueIsFull() throws Exception {
        server.stop(0); // nothing is listening, so every send fails and the queue backs up
        HttpEventPublisher publisher = HttpEventPublisher.start(url, FAST);
        for (int i = 0; i < 1000; i++) {
            publisher.publish("STROKE", "K3QX7", payload(i));
        }
        assertTrue(publisher.droppedCount() >= 1000 - 100 - 50, "only the queue and one batch can be held");
        publisher.close();
    }

    @Test
    void closeSendsWhatIsStillQueued() throws Exception {
        HttpEventPublisher publisher = HttpEventPublisher.start(url, new HttpEventPublisher.Config(100, 50, 10_000, 10, 50));
        for (int i = 0; i < 10; i++) {
            publisher.publish("GUESS", "K3QX7", payload(i));
        }
        // Let the sender pick the events up and start waiting out its 10 second linger.
        Thread.sleep(200);
        long started = System.nanoTime();
        publisher.close();
        long tookMs = (System.nanoTime() - started) / 1_000_000;
        assertEquals(10, received());
        assertTrue(tookMs < 2000, "close should cut the linger short, took " + tookMs + "ms");
    }

    @Test
    void noSinkIsUsedWithoutAnIngestUrl() {
        // The test JVM does not set MINISTREAM_INGEST_URL, so the game must not publish anything.
        if (System.getenv("MINISTREAM_INGEST_URL") == null) {
            assertEquals(EventSink.NONE, EventSink.fromEnvironment());
        }
    }
}
