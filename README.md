# Doodle Room

*Written with the help of Claude.*

A collaborate whiteboard made to draw with friends. This started as a free-draw whiteboard, and now also has a full skribbl.io-style **Pictionary game mode** — join a lobby with a room code, take turns drawing a chosen word while everyone else guesses in a chat, with close-guess hints and progressive letter reveals.

On load, `index.html` asks which mode you want: **Free Draw** (the original whiteboard) or **Play Pictionary** (`pictionary.html`).

## How it works

The project has two independent modes, each with its own frontend page and backend server/port:

| Mode | Frontend | Backend | Port |
| --- | --- | --- | --- |
| Free Draw | `index.html` | `WhiteboardServer` (`src/main/java/com/whiteboard/`) | 8080 |
| Pictionary | `pictionary.html` | `PictionaryServer` (`src/main/java/com/pictionary/`) | 8081 |

Both are pure HTML/CSS/JavaScript on the frontend (no build step) talking to a small Java WebSocket server that acts as the message switchboard/game authority.

```
Browser A ──┐
            ├──▶  WhiteboardServer (port 8080)   ──▶ broadcasts draw events to all peers
Browser B ──┘

Browser A ──┐
            ├──▶  PictionaryServer (port 8081)   ──▶ per-room lobby, turns, chat/guesses, scoring
Browser B ──┘
```

## Requirements

- **JDK 17+** — check with `java -version`
- **Maven 3.6+** — check with `mvn -v`
- A modern browser

## Quick start

### Free Draw

```bash
chmod +x start-server.sh
./start-server.sh
```

Then open `index.html`, pick **Free Draw** — and open it in a second tab or window to test the collaboration.

Other ways to run it:

```bash
./start-server.sh 9090           # custom port
SKIP_BUILD=1 ./start-server.sh   # skip rebuild, run existing jar
```

If you'd rather drive Maven yourself:

```bash
mvn clean package
java -jar target/collaborative-whiteboard-1.0-SNAPSHOT.jar
```

You should see `Whiteboard server started on ws://localhost:8080` in the terminal.

### Pictionary

Both modes share one Maven build, so building either one builds both:

```bash
chmod +x start-pictionary-server.sh
./start-pictionary-server.sh
```

Then open `pictionary.html` (or go through `index.html` → **Play Pictionary**) in 2+ tabs: one creates a room and shares the room code, the others join with it. The host configures rounds / draw time / word bank in the lobby, then starts the game.

```bash
./start-pictionary-server.sh 9091           # custom port
SKIP_BUILD=1 ./start-pictionary-server.sh   # skip rebuild, run existing jar
```

Or manually, since it's the same jar as the whiteboard server, just a different main class:

```bash
mvn clean package
java -cp target/collaborative-whiteboard-1.0-SNAPSHOT.jar com.pictionary.PictionaryServer
```

You should see `Pictionary server started on ws://localhost:8081` in the terminal.

## Deploying to Render

Render hosts the game as two services. One is a Java server that runs both modes on one port. The other is a static site that serves the pages. `render.yaml` describes both.

Locally the modes still use two servers on ports 8080 and 8081. When hosted, `DoodleRoomServer` handles both. Clients on `/pictionary` reach the Pictionary game and clients on `/draw` reach the whiteboard. It listens on the port in the `PORT` variable.

1. Push the repo to GitHub.
2. In Render, choose New and then Blueprint, and pick the repo.
3. Render asks for `DOODLE_SERVER`. Enter `doodle-room-server.onrender.com`.
4. When both services finish deploying, open the server in the Render dashboard and check its URL. If it differs from what you entered, update `DOODLE_SERVER` on the `doodle-room` site and redeploy it.
5. Open the `doodle-room` site URL to play.

The free plan puts the server to sleep after 15 minutes with no traffic. The first visit after that can take about a minute while it wakes up. Rooms and games live in memory, so they reset whenever the server restarts.

## Project layout

```
whiteboard/
├── pom.xml                          # Maven config: dependencies, build settings (shared by both modes)
├── index.html                       # Free Draw frontend + mode-select landing screen
├── pictionary.html                  # Pictionary game frontend
├── config.js                        # Deployed server host, empty for local play
├── Dockerfile                       # Builds and runs the combined server for hosting
├── render.yaml                      # Render Blueprint for the server and the static site
├── start-server.sh                  # Build + run helper — Free Draw (port 8080)
├── start-pictionary-server.sh       # Build + run helper — Pictionary (port 8081)
├── src/main/java/com/doodleroom/
│   └── DoodleRoomServer.java        # Hosted entry point that runs both modes on one port
├── src/main/java/com/whiteboard/
│   ├── WhiteboardServer.java        # Entry point + WebSocket lifecycle handlers
│   ├── RoomManager.java             # Broadcast logic, session map, history buffer
│   ├── UserSession.java             # Per-user state (id, name, assigned color)
│   └── DrawEvent.java               # Message data container (serialized as JSON)
├── src/main/java/com/pictionary/
│   ├── PictionaryServer.java        # Entry point + WebSocket lifecycle handlers
│   ├── GameManager.java             # Room-code registry; routes sockets to their GameRoom
│   ├── GameRoom.java                # Per-lobby state machine: turns, timers, guessing, scoring
│   ├── GameEventReporter.java       # Turns what happens in a room into analytics events
│   ├── Player.java                  # Per-player state (id, name, color, score, host and bot flags)
│   ├── WordBank.java                # Built-in categorized word lists + word-option picker
│   └── events/
│       ├── EventSink.java           # Where analytics events go, off unless configured
│       └── HttpEventPublisher.java  # Batches events and POSTs them to the ingest gateway
├── src/test/java/com/pictionary/    # Tests for the event publisher and GameRoom's events
└── target/                          # Maven build output (gitignored)
```

## Message protocol

### Free Draw (`WhiteboardServer`, port 8080)

Clients and the server exchange JSON messages over the WebSocket. Every message has a `type`:

| Type         | Sent by | Purpose                                  |
| ------------ | ------- | ---------------------------------------- |
| `USER_JOIN`  | client  | Initial handshake with username          |
| `USER_LEAVE` | server  | Announces a user disconnected            |
| `DRAW`       | both    | A single point in a freehand stroke      |
| `LINE`       | both    | A straight line segment                  |
| `CLEAR`      | both    | Clears the entire canvas                 |
| `CURSOR`     | both    | Broadcasts a user's cursor position      |

Example draw event:

```json
{
  "type": "DRAW",
  "userId": "user_a3f9",
  "username": "Alice",
  "color": "#7F77DD",
  "brushSize": 4,
  "x": 120.5,
  "y": 88.0,
  "startStroke": true
}
```

Each stroke keeps the brush color its user picked. The server uses the user's assigned color only when a stroke's color is not a valid hex code. New connections receive a replay of the last 500 events so the board looks consistent on join.

### Pictionary (`PictionaryServer`, port 8081)

Every room runs a state machine: `LOBBY → PICKING_WORD → DRAWING → TURN_END → (next turn or) GAME_OVER`.

Client → server:

| Type                  | Sent by         | Purpose                                              |
| --------------------- | --------------- | ----------------------------------------------------- |
| `CREATE_ROOM`         | anyone          | Create a new lobby; sender becomes host. Bots add `"clientType": "bot"` |
| `JOIN_ROOM`           | anyone          | Join an existing lobby by room code. Bots add `"clientType": "bot"` |
| `LEAVE_ROOM`          | anyone          | Leave the current lobby                               |
| `LOBBY_UPDATE_CONFIG` | host, in LOBBY  | Set rounds / draw time / word categories / custom words / `customOnly` |
| `START_GAME`          | host, in LOBBY  | Shuffle turn order and begin round 1                  |
| `RESTART_GAME`        | host, after GAME_OVER | Reset scores and return to the lobby            |
| `WORD_CHOICE`         | current drawer  | Pick one of the 3 offered words                       |
| `DRAW` / `LINE` / `CLEAR` | current drawer | Same shape as the whiteboard's draw events, relayed to the room |
| `CHAT_GUESS`          | anyone          | A chat message; evaluated as a guess if you're an active guesser |
| `REACTION`            | guessers, while DRAWING | An emoji reaction to the drawing, like `{"type":"REACTION","emoji":"🔥"}` |
| `VOTE_KICK_START`     | guessers, once per turn | Start a vote to kick the current drawer. The starter counts as a yes |
| `VOTE_KICK_VOTE`      | guessers        | `{"yes": true}` to kick or `{"yes": false}` to keep the drawer |

Server → client:

| Type            | Sent to        | Purpose                                                        |
| --------------- | -------------- | ---------------------------------------------------------------- |
| `YOU_ARE`       | one connection | Tells a newly-joined socket its own player id                   |
| `ROOM_STATE`    | one or all     | Full snapshot: room code, players, config, phase, current turn  |
| `PLAYER_JOINED` / `PLAYER_LEFT` | all | A player connected/disconnected                            |
| `GAME_STARTED`  | all            | The lobby just started a game, with its `gameId`                 |
| `TURN_START`    | all            | Who's drawing this turn, the round number, and the `gameId` and `turnId` |
| `WORD_OPTIONS`  | drawer only    | The 3 words to choose from                                        |
| `YOUR_WORD`     | drawer only    | The word they picked                                              |
| `WORD_SELECTED` | all            | The masked word (`"_ _ _"`) and draw time for this turn          |
| `TIMER_TICK`    | all            | Seconds remaining, once per second                                |
| `LETTER_REVEAL` | all            | An updated masked word with one more letter revealed              |
| `CHAT_MESSAGE`  | all            | `kind: "normal" \| "close" \| "correct"` — see below              |
| `SCORE_UPDATE`  | all            | Latest scores after a correct guess                               |
| `REACTION`      | all            | An emoji someone sent, with their name and color                  |
| `VOTE_KICK_UPDATE` | all         | A running vote: who started it, the drawer, voter and yes ids, seconds left |
| `VOTE_KICK_RESULT` | all         | How a vote ended. `reason` is `unanimous`, `voted_no`, `timeout`, `turn_over`, or `cancelled` |
| `KICKED`        | kicked drawer  | You were voted out. The server stops routing your messages to the room |
| `TURN_END`      | all            | Reveals the real word; reason is `timeout`, `all_guessed`, `drawer_left`, or `drawer_kicked` |
| `GAME_OVER`     | all            | Final scores, sorted highest first                                 |
| `ERROR`         | one connection | A rejected action (wrong turn, room not found, etc.)               |

**Guess evaluation** (`CHAT_MESSAGE.kind`): an exact case-insensitive match is `correct` (hides the raw guess, shows "🎉 X guessed it!" instead, and awards points); a guess exactly one Levenshtein edit away from the word is `close` (shown with a 🔥 "so close!" tag); everything else is plain `normal` chat.

**Scoring**: a correct guess earns `max(20, 100 - 20×priorCorrectGuessers) + min(30, secondsLeft/2)` points (faster and earlier guesses score more); the drawer earns a flat +10 per correct guesser.

**Reactions**: while someone draws, the other players can send emoji that float up over the drawing for everyone. The server accepts only the emoji in `GameRoom.REACTIONS`, ignores the drawer, and takes at most one reaction per player every 250ms.

**Vote kick**: while someone picks a word or draws, any guesser can start a vote to kick them. It needs at least 3 players in the room, and a running vote is cancelled if fewer remain. Every human guesser has to vote yes. Bots don't vote and aren't counted. One no vote or 20 seconds without agreement ends the vote. Each guesser can start one vote per drawer's turn. A kicked drawer is removed from the room and the turn ends with reason `drawer_kicked`.

**Custom words only**: when the host sets `customOnly`, turns use only the host's custom words and skip the built-in categories. The game needs at least 3 different custom words to start this way.

**Letter reveals**: up to `min(5, letterCount/2)` random letters are revealed at evenly spaced points across the configured draw time.

## Analytics events

The Pictionary server can report what happens in each game to
[mini-stream](https://github.com/dvdliu/mini-stream), a streaming analytics pipeline. It's off
by default. Set `MINISTREAM_INGEST_URL` to the pipeline's ingest gateway to turn it on.

```bash
MINISTREAM_INGEST_URL=http://localhost:8090/v1/events ./start-pictionary-server.sh
```

When it's on, `GameRoom` reports each step of a game, such as a room being created, a player
joining, a turn starting, a word being chosen, each stroke, each guess, a turn ending, and the
game ending. Every event carries the room code and an event time, and turn events also carry a
game id and turn id so the pipeline can piece a turn back together.

A few things are deliberate.

- **Nothing personal is sent.** Players are identified by their random id and whether they're
  a bot. Names are never sent, and a guess is reported only as `normal`, `close`, or `correct`,
  never as the text someone typed.
- **Strokes are summarized.** The drawer's browser sends a `DRAW` message for every mouse
  movement. Instead of one event per point, each stroke becomes one `STROKE` event with its
  point count and brush size.
- **Bots are labeled.** A client that joins with `"clientType": "bot"`, like the
  [AI player](https://github.com/dvdliu/doodle-room-ai-player), is flagged on every event about
  it, so the pipeline can compare AI and human players. Bots play by exactly the same rules.
- **Analytics can't slow a game down.** Publishing only adds the event to an in-memory queue.
  A background thread sends batches over HTTP. If the gateway is down, the batch is retried
  with backoff, and if the queue fills up during a long outage, new events are dropped and
  counted instead of stalling the game.

## Tests

```bash
mvn test
```

`HttpEventPublisherTest` runs the publisher against a fake gateway and covers batching, retries
after an outage, refused batches, a full queue, and sending what's left on shutdown.
`GameRoomEventsTest` plays real turns through `GameRoom` with fake sockets and checks every
event it reports, including that no names or chat text get out.

## Dependencies

Pulled in by Maven from `pom.xml`:

- [`Java-WebSocket`](https://github.com/TooTallNate/Java-WebSocket) — WebSocket server implementation
- [`Gson`](https://github.com/google/gson) — JSON serialization
- `slf4j-simple` — logging
- [`JUnit 5`](https://junit.org/junit5/) — tests only

