package com.pictionary;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Plays turns through GameRoom with fake sockets and checks the vote kick rules. */
class VoteKickTest {

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);
    private final Map<WebSocket, List<JsonObject>> inbox = new ConcurrentHashMap<>();
    private final List<WebSocket> kicked = new CopyOnWriteArrayList<>();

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

    private long count(WebSocket socket, String type) {
        return inbox.get(socket).stream().filter(m -> m.get("type").getAsString().equals(type)).count();
    }

    private JsonObject last(WebSocket socket, String type) {
        List<JsonObject> got = inbox.get(socket);
        for (int i = got.size() - 1; i >= 0; i--) {
            if (got.get(i).get("type").getAsString().equals(type)) return got.get(i);
        }
        throw new AssertionError("no " + type + " was sent to this socket");
    }

    /** A started game with its sockets in join order and the drawer's socket picked out. */
    private record Game(GameRoom room, List<WebSocket> sockets, WebSocket drawer, List<WebSocket> guessers) {
    }

    /** Starts a game with these players. A name starting with "bot" joins as a bot. */
    private Game start(String... names) {
        GameRoom room = new GameRoom("VOTES", scheduler);
        room.setKickListener(kicked::add);
        List<WebSocket> sockets = new ArrayList<>();
        List<Player> players = new ArrayList<>();
        for (String name : names) {
            WebSocket s = fakeSocket();
            sockets.add(s);
            players.add(room.addPlayer(s, name, name.startsWith("bot")));
        }
        room.handleMessage(sockets.get(0), msg("{\"type\":\"START_GAME\"}"));

        String drawerId = last(sockets.get(0), "TURN_START").get("drawerId").getAsString();
        WebSocket drawer = null;
        List<WebSocket> guessers = new ArrayList<>();
        for (int i = 0; i < sockets.size(); i++) {
            if (players.get(i).getId().equals(drawerId)) drawer = sockets.get(i);
            else if (!players.get(i).isBot()) guessers.add(sockets.get(i));
        }
        return new Game(room, sockets, drawer, guessers);
    }

    private static void startVote(Game g, WebSocket from) {
        g.room().handleMessage(from, msg("{\"type\":\"VOTE_KICK_START\"}"));
    }

    private static void vote(Game g, WebSocket from, boolean yes) {
        g.room().handleMessage(from, msg("{\"type\":\"VOTE_KICK_VOTE\",\"yes\":" + yes + "}"));
    }

    @Test
    void aUnanimousVoteKicksTheDrawer() {
        Game g = start("Ann", "Bo", "Cy");
        WebSocket a = g.guessers().get(0);
        WebSocket b = g.guessers().get(1);

        startVote(g, a);
        JsonObject update = last(b, "VOTE_KICK_UPDATE");
        assertEquals(2, update.getAsJsonArray("voterIds").size());
        assertEquals(1, update.getAsJsonArray("yesIds").size(), "the starter counts as a yes");
        assertEquals(0, count(g.drawer(), "KICKED"));

        // The drawer cannot vote, so their no is ignored.
        vote(g, g.drawer(), false);
        assertEquals(0, count(a, "VOTE_KICK_RESULT"));

        vote(g, b, true);
        assertEquals(1, count(g.drawer(), "KICKED"));
        assertTrue(last(a, "VOTE_KICK_RESULT").get("passed").getAsBoolean());
        assertEquals("drawer_kicked", last(a, "TURN_END").get("reason").getAsString());
        assertEquals(2, last(a, "ROOM_STATE").getAsJsonArray("players").size());
        assertEquals(List.of(g.drawer()), kicked);
    }

    @Test
    void oneNoVoteEndsTheVoteAndTheStarterCannotStartAnother() {
        Game g = start("Ann", "Bo", "Cy");
        WebSocket a = g.guessers().get(0);
        WebSocket b = g.guessers().get(1);

        startVote(g, a);
        vote(g, b, false);
        JsonObject result = last(a, "VOTE_KICK_RESULT");
        assertFalse(result.get("passed").getAsBoolean());
        assertEquals("voted_no", result.get("reason").getAsString());
        assertEquals(0, count(g.drawer(), "KICKED"));

        // Ann already started one this turn. Bo has not, so Bo still can.
        startVote(g, a);
        assertEquals("You already started a vote this turn.", last(a, "ERROR").get("message").getAsString());
        long updatesBefore = count(a, "VOTE_KICK_UPDATE");
        startVote(g, b);
        assertEquals(updatesBefore + 1, count(a, "VOTE_KICK_UPDATE"));
    }

    @Test
    void onlyOneVoteRunsAtATime() {
        Game g = start("Ann", "Bo", "Cy");
        startVote(g, g.guessers().get(0));
        startVote(g, g.guessers().get(1));
        assertEquals("A vote is already running.", last(g.guessers().get(1), "ERROR").get("message").getAsString());
    }

    @Test
    void botsDoNotVote() {
        Game g = start("Ann", "Bo", "bot");
        startVote(g, g.guessers().get(0));
        if (g.guessers().size() == 1) {
            // A human draws, so the other human is the only voter and their own yes is unanimous.
            assertEquals(1, count(g.drawer(), "KICKED"));
        } else {
            // The bot draws, so both humans must vote yes.
            assertEquals(0, count(g.drawer(), "KICKED"));
            vote(g, g.guessers().get(1), true);
            assertEquals(1, count(g.drawer(), "KICKED"));
        }
    }

    @Test
    void twoPlayersCannotVoteKick() {
        Game g = start("Ann", "Bo");
        WebSocket guesser = g.guessers().get(0);
        startVote(g, guesser);
        assertEquals("Vote kick needs at least 3 players.", last(guesser, "ERROR").get("message").getAsString());
        assertEquals(0, count(g.drawer(), "KICKED"));
    }

    @Test
    void aVoteIsCancelledWhenOnlyTwoPlayersAreLeft() {
        Game g = start("Ann", "Bo", "Cy");
        WebSocket a = g.guessers().get(0);
        startVote(g, a);
        g.room().removePlayer(g.guessers().get(1));
        assertEquals("cancelled", last(a, "VOTE_KICK_RESULT").get("reason").getAsString());
        assertEquals(0, count(g.drawer(), "KICKED"));
    }

    @Test
    void theDrawerCannotStartAVote() {
        Game g = start("Ann", "Bo", "Cy");
        startVote(g, g.drawer());
        assertEquals(0, count(g.guessers().get(0), "VOTE_KICK_UPDATE"));
    }
}
