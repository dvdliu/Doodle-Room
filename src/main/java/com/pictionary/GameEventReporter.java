package com.pictionary;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.pictionary.events.EventSink;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * Turns what happens in one {@link GameRoom} into analytics events for an {@link EventSink}.
 *
 * Events identify players by id and an isBot flag only. Names and chat text are never sent,
 * so a guess is reported by its kind (normal, close, or correct) and not by what was typed.
 *
 * The drawer's client sends one DRAW message per mouse movement, which would be far too many
 * events. So points are counted up and reported as one STROKE when the stroke ends, which is
 * when the next stroke starts, a line or clear comes in, or the turn ends.
 *
 * Every method is called with the room's lock held, so there is no locking here.
 */
final class GameEventReporter {

    private final EventSink sink;
    private final String roomCode;

    // The freehand stroke being drawn right now, if any.
    private int pendingPoints;
    private int pendingBrushSize;
    private int strokesThisTurn;

    GameEventReporter(EventSink sink, String roomCode) {
        this.sink = sink;
        this.roomCode = roomCode;
    }

    void roomCreated(Player host) {
        JsonObject p = new JsonObject();
        p.addProperty("hostId", host.getId());
        p.addProperty("hostIsBot", host.isBot());
        emit("ROOM_CREATED", p);
    }

    void playerJoined(Player player, int playerCount) {
        JsonObject p = playerFields(player);
        p.addProperty("playerCount", playerCount);
        emit("PLAYER_JOINED", p);
    }

    void playerLeft(Player player, int playerCount, GameRoom.Phase phase) {
        JsonObject p = playerFields(player);
        p.addProperty("playerCount", playerCount);
        p.addProperty("phase", phase.name());
        emit("PLAYER_LEFT", p);
    }

    void gameStarted(String gameId, int rounds, int drawSeconds, Set<String> categories,
                     int customWordCount, Collection<Player> players) {
        JsonObject p = new JsonObject();
        p.addProperty("gameId", gameId);
        p.addProperty("rounds", rounds);
        p.addProperty("drawSeconds", drawSeconds);
        JsonArray cats = new JsonArray();
        categories.forEach(cats::add);
        p.add("categories", cats);
        p.addProperty("customWordCount", customWordCount);
        p.addProperty("playerCount", players.size());
        p.addProperty("botCount", players.stream().filter(Player::isBot).count());
        emit("GAME_STARTED", p);
    }

    void turnStarted(String gameId, String turnId, int round, Player drawer) {
        strokesThisTurn = 0;
        pendingPoints = 0;
        JsonObject p = turnFields(gameId, turnId);
        p.addProperty("round", round);
        p.addProperty("drawerId", drawer.getId());
        p.addProperty("drawerIsBot", drawer.isBot());
        emit("TURN_STARTED", p);
    }

    void wordChosen(String gameId, String turnId, String word, String category, List<String> options,
                    boolean autoPicked, Player drawer) {
        JsonObject p = turnFields(gameId, turnId);
        p.addProperty("word", word);
        p.addProperty("category", category);
        JsonArray offered = new JsonArray();
        options.forEach(offered::add);
        p.add("optionsOffered", offered);
        p.addProperty("autoPicked", autoPicked);
        p.addProperty("drawerIsBot", drawer.isBot());
        emit("WORD_CHOSEN", p);
    }

    /** Called for every DRAW, LINE, or CLEAR the drawer sends during a turn. */
    void drawMessage(String gameId, String turnId, Player drawer, String type, int brushSize, boolean startStroke) {
        switch (type) {
            case "DRAW":
                if (startStroke || pendingPoints == 0) {
                    flushStroke(gameId, turnId, drawer);
                    pendingBrushSize = brushSize;
                }
                pendingPoints++;
                break;
            case "LINE":
                flushStroke(gameId, turnId, drawer);
                emitStroke(gameId, turnId, drawer, "line", 2, brushSize);
                break;
            case "CLEAR":
                flushStroke(gameId, turnId, drawer);
                emitStroke(gameId, turnId, drawer, "clear", 0, 0);
                break;
            default:
                break;
        }
    }

    void flushStroke(String gameId, String turnId, Player drawer) {
        if (pendingPoints > 0) {
            emitStroke(gameId, turnId, drawer, "pen", pendingPoints, pendingBrushSize);
            pendingPoints = 0;
        }
    }

    private void emitStroke(String gameId, String turnId, Player drawer, String tool, int points, int brushSize) {
        if (!"clear".equals(tool)) {
            strokesThisTurn++;
        }
        JsonObject p = turnFields(gameId, turnId);
        p.addProperty("drawerIsBot", drawer != null && drawer.isBot());
        p.addProperty("tool", tool);
        p.addProperty("pointCount", points);
        p.addProperty("brushSize", brushSize);
        p.addProperty("clear", "clear".equals(tool));
        emit("STROKE", p);
    }

    /**
     * @param kind         normal, close, or correct
     * @param points       points earned, 0 unless correct
     * @param correctOrder 1 for the first correct guesser this turn, 2 for the second, 0 if not correct
     */
    void guess(String gameId, String turnId, Player player, String kind, int secondsLeft, int points, int correctOrder) {
        JsonObject p = turnFields(gameId, turnId);
        p.addProperty("playerId", player.getId());
        p.addProperty("isBot", player.isBot());
        p.addProperty("kind", kind);
        p.addProperty("secondsLeft", secondsLeft);
        p.addProperty("points", points);
        p.addProperty("correctOrder", correctOrder);
        emit("GUESS", p);
    }

    /**
     * @param word        the word for this turn, or null if the turn ended before one was chosen
     * @param secondsUsed seconds of drawing time used, 0 if drawing never started
     */
    void turnEnded(String gameId, String turnId, Player drawer, String word, String reason,
                   int correctCount, int guesserCount, int secondsUsed) {
        flushStroke(gameId, turnId, drawer);
        JsonObject p = turnFields(gameId, turnId);
        p.addProperty("word", word);
        p.addProperty("reason", reason);
        p.addProperty("correctCount", correctCount);
        p.addProperty("guesserCount", guesserCount);
        p.addProperty("secondsUsed", secondsUsed);
        p.addProperty("strokeCount", strokesThisTurn);
        p.addProperty("drawerIsBot", drawer != null && drawer.isBot());
        emit("TURN_ENDED", p);
    }

    /** @param ranked players sorted by final score, highest first */
    void gameOver(String gameId, int roundsPlayed, List<Player> ranked) {
        JsonObject p = new JsonObject();
        p.addProperty("gameId", gameId);
        p.addProperty("roundsPlayed", roundsPlayed);
        JsonArray scores = new JsonArray();
        for (int i = 0; i < ranked.size(); i++) {
            Player player = ranked.get(i);
            JsonObject s = playerFields(player);
            s.addProperty("score", player.getScore());
            s.addProperty("rank", i + 1);
            scores.add(s);
        }
        p.add("scores", scores);
        emit("GAME_OVER", p);
    }

    private static JsonObject playerFields(Player player) {
        JsonObject p = new JsonObject();
        p.addProperty("playerId", player.getId());
        p.addProperty("isBot", player.isBot());
        return p;
    }

    private static JsonObject turnFields(String gameId, String turnId) {
        JsonObject p = new JsonObject();
        p.addProperty("gameId", gameId);
        p.addProperty("turnId", turnId);
        return p;
    }

    private void emit(String type, JsonObject payload) {
        try {
            sink.publish(type, roomCode, payload);
        } catch (RuntimeException e) {
            // Analytics must never break a game. Sinks should not throw, but just in case.
        }
    }
}
