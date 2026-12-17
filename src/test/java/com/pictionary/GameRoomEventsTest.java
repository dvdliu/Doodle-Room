package com.pictionary;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.pictionary.events.EventSink;
import org.java_websocket.WebSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Plays real turns through GameRoom with fake sockets and checks the analytics events it reports. */
class GameRoomEventsTest {

    private record Event(String type, String roomCode, JsonObject payload) {
    }

    private final List<Event> events = new CopyOnWriteArrayList<>();
    private final EventSink recorder = (type, roomCode, payload) -> events.add(new Event(type, roomCode, payload));
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);
    private final Map<WebSocket, List<JsonObject>> inbox = new ConcurrentHashMap<>();

    @AfterEach
    void stop() {
        scheduler.shutdownNow();
    }

    /** A WebSocket that is always open and keeps every message sent to it. */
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

    private List<String> types() {
        return events.stream().map(Event::type).collect(Collectors.toList());
    }

    private List<Event> ofType(String type) {
        return events.stream().filter(e -> e.type().equals(type)).collect(Collectors.toList());
    }

    private JsonObject lastFrom(WebSocket socket, String type) {
        List<JsonObject> got = inbox.get(socket);
        for (int i = got.size() - 1; i >= 0; i--) {
            if (got.get(i).get("type").getAsString().equals(type)) return got.get(i);
        }
        throw new AssertionError("no " + type + " was sent to this socket");
    }

    @Test
    void aFullTurnReportsEveryStepWithoutChatText() {
        GameRoom room = new GameRoom("ABCDE", scheduler, recorder);
        WebSocket humanSocket = fakeSocket();
        WebSocket botSocket = fakeSocket();
        Player human = room.addPlayer(humanSocket, "Ann", false);
        Player bot = room.addPlayer(botSocket, "Claude", true);

        room.handleMessage(humanSocket, msg("{\"type\":\"START_GAME\"}"));
        String drawerId = ofType("TURN_STARTED").get(0).payload().get("drawerId").getAsString();
        WebSocket drawer = drawerId.equals(human.getId()) ? humanSocket : botSocket;
        WebSocket guesser = drawer == humanSocket ? botSocket : humanSocket;
        Player guesserPlayer = guesser == humanSocket ? human : bot;

        String word = lastFrom(drawer, "WORD_OPTIONS").getAsJsonArray("words").get(0).getAsString();
        room.handleMessage(drawer, msg("{\"type\":\"WORD_CHOICE\",\"word\":\"" + word + "\"}"));

        // A 4 point stroke, a 2 point stroke, a straight line, and a clear.
        room.handleMessage(drawer, msg("{\"type\":\"DRAW\",\"x\":0.1,\"y\":0.1,\"brushSize\":4,\"startStroke\":true}"));
        for (int i = 0; i < 3; i++) {
            room.handleMessage(drawer, msg("{\"type\":\"DRAW\",\"x\":0.2,\"y\":0.2,\"brushSize\":4,\"startStroke\":false}"));
        }
        room.handleMessage(drawer, msg("{\"type\":\"DRAW\",\"x\":0.5,\"y\":0.5,\"brushSize\":8,\"startStroke\":true}"));
        room.handleMessage(drawer, msg("{\"type\":\"DRAW\",\"x\":0.6,\"y\":0.6,\"brushSize\":8,\"startStroke\":false}"));
        room.handleMessage(drawer, msg("{\"type\":\"LINE\",\"x\":0,\"y\":0,\"x2\":1,\"y2\":1,\"brushSize\":2}"));
        room.handleMessage(drawer, msg("{\"type\":\"CLEAR\"}"));
        // Only the drawer may draw, so this is ignored.
        room.handleMessage(guesser, msg("{\"type\":\"DRAW\",\"x\":0.6,\"y\":0.6,\"brushSize\":8,\"startStroke\":true}"));

        room.handleMessage(guesser, msg("{\"type\":\"CHAT_GUESS\",\"text\":\"zzzzzz secret text\"}"));
        room.handleMessage(guesser, msg("{\"type\":\"CHAT_GUESS\",\"text\":\"" + word + "x\"}"));
        room.handleMessage(guesser, msg("{\"type\":\"CHAT_GUESS\",\"text\":\"" + word + "\"}"));

        assertEquals(List.of(
                "ROOM_CREATED", "PLAYER_JOINED", "PLAYER_JOINED", "GAME_STARTED", "TURN_STARTED", "WORD_CHOSEN",
                "STROKE", "STROKE", "STROKE", "STROKE", "GUESS", "GUESS", "GUESS", "TURN_ENDED"), types());
        assertTrue(events.stream().allMatch(e -> e.roomCode().equals("ABCDE")));

        JsonObject joinedBot = ofType("PLAYER_JOINED").get(1).payload();
        assertTrue(joinedBot.get("isBot").getAsBoolean());
        assertEquals(2, joinedBot.get("playerCount").getAsInt());
        assertEquals(1, ofType("GAME_STARTED").get(0).payload().get("botCount").getAsInt());

        JsonObject chosen = ofType("WORD_CHOSEN").get(0).payload();
        assertEquals(word, chosen.get("word").getAsString());
        assertFalse(chosen.get("autoPicked").getAsBoolean());
        assertEquals(3, chosen.getAsJsonArray("optionsOffered").size());
        assertTrue(List.of("easy", "medium", "hard").contains(chosen.get("category").getAsString()));

        List<Event> strokes = ofType("STROKE");
        assertEquals(4, strokes.get(0).payload().get("pointCount").getAsInt());
        assertEquals(4, strokes.get(0).payload().get("brushSize").getAsInt());
        assertEquals(2, strokes.get(1).payload().get("pointCount").getAsInt());
        assertEquals("line", strokes.get(2).payload().get("tool").getAsString());
        assertTrue(strokes.get(3).payload().get("clear").getAsBoolean());

        List<Event> guesses = ofType("GUESS");
        assertEquals("normal", guesses.get(0).payload().get("kind").getAsString());
        assertEquals("close", guesses.get(1).payload().get("kind").getAsString());
        JsonObject correct = guesses.get(2).payload();
        assertEquals("correct", correct.get("kind").getAsString());
        assertEquals(1, correct.get("correctOrder").getAsInt());
        assertTrue(correct.get("points").getAsInt() > 0);
        assertEquals(guesserPlayer.isBot(), correct.get("isBot").getAsBoolean());

        JsonObject ended = ofType("TURN_ENDED").get(0).payload();
        assertEquals("all_guessed", ended.get("reason").getAsString());
        assertEquals(word, ended.get("word").getAsString());
        assertEquals(1, ended.get("correctCount").getAsInt());
        assertEquals(1, ended.get("guesserCount").getAsInt());
        assertEquals(3, ended.get("strokeCount").getAsInt(), "a clear is not a stroke");

        // Every event in the turn shares the game and turn ids, and players are told the same ids.
        String gameId = ofType("GAME_STARTED").get(0).payload().get("gameId").getAsString();
        String turnId = ofType("TURN_STARTED").get(0).payload().get("turnId").getAsString();
        assertEquals(gameId, lastFrom(guesser, "GAME_STARTED").get("gameId").getAsString());
        assertEquals(turnId, lastFrom(guesser, "TURN_START").get("turnId").getAsString());
        assertEquals(gameId, lastFrom(guesser, "TURN_START").get("gameId").getAsString());
        for (Event e : events.subList(4, events.size())) {
            assertEquals(gameId, e.payload().get("gameId").getAsString(), e.type());
            assertEquals(turnId, e.payload().get("turnId").getAsString(), e.type());
        }

        String everything = events.toString();
        assertFalse(everything.contains("secret text"), "chat text must never be reported");
        assertFalse(everything.contains("Ann") || everything.contains("Claude"), "names must never be reported");

        // The guesser leaves during the pause after the turn. That ends the game, and the turn
        // that already ended is not reported a second time.
        room.removePlayer(guesser);
        assertEquals(List.of("PLAYER_LEFT", "GAME_OVER"), types().subList(14, 16));
        assertEquals(1, ofType("TURN_ENDED").size());
        JsonObject over = ofType("GAME_OVER").get(0).payload();
        assertEquals(gameId, over.get("gameId").getAsString());
        assertEquals(1, over.getAsJsonArray("scores").size());
        assertEquals(1, over.getAsJsonArray("scores").get(0).getAsJsonObject().get("rank").getAsInt());
    }

    private long countFrom(WebSocket socket, String type) {
        return inbox.get(socket).stream().filter(m -> m.get("type").getAsString().equals(type)).count();
    }

    @Test
    void onlyGuessersCanReactAndOnlyWhileTheDrawerDraws() throws InterruptedException {
        GameRoom room = new GameRoom("REACT", scheduler, recorder);
        WebSocket a = fakeSocket();
        WebSocket b = fakeSocket();
        Player playerA = room.addPlayer(a, "Ann", false);
        room.addPlayer(b, "Bo", false);

        room.handleMessage(a, msg("{\"type\":\"START_GAME\"}"));
        String drawerId = ofType("TURN_STARTED").get(0).payload().get("drawerId").getAsString();
        WebSocket drawer = drawerId.equals(playerA.getId()) ? a : b;
        WebSocket guesser = drawer == a ? b : a;

        // Ignored while the drawer is still picking a word.
        room.handleMessage(guesser, msg("{\"type\":\"REACTION\",\"emoji\":\"🔥\"}"));
        assertEquals(0, countFrom(drawer, "REACTION"));

        String word = lastFrom(drawer, "WORD_OPTIONS").getAsJsonArray("words").get(0).getAsString();
        room.handleMessage(drawer, msg("{\"type\":\"WORD_CHOICE\",\"word\":\"" + word + "\"}"));

        room.handleMessage(guesser, msg("{\"type\":\"REACTION\",\"emoji\":\"🔥\"}"));
        assertEquals(1, countFrom(drawer, "REACTION"));
        assertEquals(1, countFrom(guesser, "REACTION"));
        JsonObject reaction = lastFrom(drawer, "REACTION");
        assertEquals("🔥", reaction.get("emoji").getAsString());
        assertFalse(reaction.get("fromName").getAsString().isEmpty());

        // Too soon after the last one, from the drawer, and not in the list.
        room.handleMessage(guesser, msg("{\"type\":\"REACTION\",\"emoji\":\"😂\"}"));
        room.handleMessage(drawer, msg("{\"type\":\"REACTION\",\"emoji\":\"😂\"}"));
        Thread.sleep(300);
        room.handleMessage(guesser, msg("{\"type\":\"REACTION\",\"emoji\":\"🍕\"}"));
        assertEquals(1, countFrom(drawer, "REACTION"));

        room.handleMessage(guesser, msg("{\"type\":\"REACTION\",\"emoji\":\"❤️\"}"));
        assertEquals(2, countFrom(drawer, "REACTION"));
    }

    @Test
    void drawerLeavingMidTurnEndsTheTurnOnce() {
        GameRoom room = new GameRoom("FGHJK", scheduler, recorder);
        List<WebSocket> sockets = new ArrayList<>();
        List<Player> players = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            WebSocket s = fakeSocket();
            sockets.add(s);
            players.add(room.addPlayer(s, "P" + i, false));
        }
        room.handleMessage(sockets.get(0), msg("{\"type\":\"START_GAME\"}"));
        String drawerId = ofType("TURN_STARTED").get(0).payload().get("drawerId").getAsString();
        int drawerIndex = 0;
        while (!players.get(drawerIndex).getId().equals(drawerId)) drawerIndex++;
        WebSocket drawer = sockets.get(drawerIndex);

        // The drawer leaves before picking a word.
        room.removePlayer(drawer);

        JsonObject ended = ofType("TURN_ENDED").get(0).payload();
        assertEquals("drawer_left", ended.get("reason").getAsString());
        assertTrue(ended.get("word").isJsonNull(), "no word was chosen yet");
        assertEquals(0, ended.get("secondsUsed").getAsInt());
        assertEquals(2, ended.get("guesserCount").getAsInt());
        assertEquals(1, ofType("TURN_ENDED").size());
        assertEquals("PICKING_WORD", ofType("PLAYER_LEFT").get(0).payload().get("phase").getAsString());
    }

    @Test
    void humanJoinsAreNotFlaggedAsBots() {
        GameRoom room = new GameRoom("LMNPQ", scheduler, recorder);
        room.addPlayer(fakeSocket(), "Ann");
        JsonObject created = ofType("ROOM_CREATED").get(0).payload();
        assertFalse(created.get("hostIsBot").getAsBoolean());
        assertFalse(ofType("PLAYER_JOINED").get(0).payload().get("isBot").getAsBoolean());
    }
}
