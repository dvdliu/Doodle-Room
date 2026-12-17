package com.pictionary;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.java_websocket.WebSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checks lobbies that play with only the host's custom words. */
class CustomWordsTest {

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);
    private final Map<WebSocket, List<JsonObject>> inbox = new ConcurrentHashMap<>();

    @AfterEach
    void stop() {
        scheduler.shutdownNow();
    }

    private WebSocket fakeSocket() {
        List<JsonObject> received = new CopyOnWriteArrayList<>();
        WebSocket socket = (WebSocket) Proxy.newProxyInstance(
                WebSocket.class.getClassLoader(), new Class<?>[]{WebSocket.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "isOpen": return true;
                        case "send":
                            if (args[0] instanceof String s) received.add(JsonParser.parseString(s).getAsJsonObject());
                            return null;
                        case "hashCode": return System.identityHashCode(proxy);
                        case "equals": return proxy == args[0];
                        case "toString": return "fakeSocket";
                        default:
                            Class<?> r = method.getReturnType();
                            if (r == boolean.class) return false;
                            if (r == int.class || r == long.class || r == short.class || r == byte.class) return 0;
                            return null;
                    }
                });
        inbox.put(socket, received);
        return socket;
    }

    private static JsonObject msg(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private List<JsonObject> all(WebSocket socket, String type) {
        return inbox.get(socket).stream().filter(m -> m.get("type").getAsString().equals(type)).toList();
    }

    @Test
    void customOnlyOffersOnlyTheHostsWords() {
        GameRoom room = new GameRoom("WORDS", scheduler);
        WebSocket host = fakeSocket();
        WebSocket guest = fakeSocket();
        room.addPlayer(host, "Ann", false);
        room.addPlayer(guest, "Bo", false);

        room.handleMessage(host, msg(
                "{\"type\":\"LOBBY_UPDATE_CONFIG\",\"customOnly\":true,\"customWords\":[\" our cat \",\"taco\",\"moon\"]}"));
        JsonObject cfg = all(host, "ROOM_STATE").get(all(host, "ROOM_STATE").size() - 1).getAsJsonObject("config");
        assertTrue(cfg.get("customOnly").getAsBoolean());
        assertEquals("our cat", cfg.getAsJsonArray("customWords").get(0).getAsString(), "words are trimmed");

        room.handleMessage(host, msg("{\"type\":\"START_GAME\"}"));
        List<JsonObject> offered = new ArrayList<>(all(host, "WORD_OPTIONS"));
        offered.addAll(all(guest, "WORD_OPTIONS"));
        assertEquals(1, offered.size());
        for (JsonElement w : offered.get(0).getAsJsonArray("words")) {
            assertTrue(Set.of("our cat", "taco", "moon").contains(w.getAsString()), w.getAsString());
        }
    }

    @Test
    void customOnlyNeedsAtLeastThreeWords() {
        GameRoom room = new GameRoom("FEWER", scheduler);
        WebSocket host = fakeSocket();
        room.addPlayer(host, "Ann", false);
        room.addPlayer(fakeSocket(), "Bo", false);

        room.handleMessage(host, msg(
                "{\"type\":\"LOBBY_UPDATE_CONFIG\",\"customOnly\":true,\"customWords\":[\"taco\",\"moon\"]}"));
        room.handleMessage(host, msg("{\"type\":\"START_GAME\"}"));
        List<JsonObject> errors = all(host, "ERROR");
        assertEquals("Add at least 3 custom words to play with only your own words.",
                errors.get(errors.size() - 1).get("message").getAsString());
        assertTrue(all(host, "GAME_STARTED").isEmpty());
    }
}
