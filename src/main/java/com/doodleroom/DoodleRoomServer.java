package com.doodleroom;

import com.pictionary.PictionaryServer;
import com.pictionary.events.EventSink;
import com.whiteboard.WhiteboardServer;
import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;

/**
 * Runs both modes on one port for hosting. Clients that connect to /pictionary go to
 * the Pictionary game. Every other path goes to the free-draw whiteboard. The two inner
 * servers are never started. This class only hands each event to the right one.
 * The port comes from the PORT environment variable, which hosts like Render set.
 */
public class DoodleRoomServer extends WebSocketServer {

    private static final Logger log = LoggerFactory.getLogger(DoodleRoomServer.class);
    private static final String PICTIONARY_PATH = "/pictionary";

    private final WhiteboardServer whiteboard;
    private final PictionaryServer pictionary;

    public DoodleRoomServer(int port, EventSink events) {
        super(new InetSocketAddress(port));
        setReuseAddr(true);
        // These ports are never bound because start() is never called on the inner servers.
        this.whiteboard = new WhiteboardServer(0);
        this.pictionary = new PictionaryServer(0, events);
    }

    private WebSocketServer route(WebSocket socket) {
        String path = socket.getResourceDescriptor();
        return path != null && path.startsWith(PICTIONARY_PATH) ? pictionary : whiteboard;
    }

    @Override
    public void onOpen(WebSocket socket, ClientHandshake handshake) {
        route(socket).onOpen(socket, handshake);
    }

    @Override
    public void onMessage(WebSocket socket, String message) {
        route(socket).onMessage(socket, message);
    }

    @Override
    public void onClose(WebSocket socket, int code, String reason, boolean remote) {
        route(socket).onClose(socket, code, reason, remote);
    }

    @Override
    public void onError(WebSocket socket, Exception ex) {
        if (socket == null) {
            log.error("Server error: {}", ex.getMessage());
            return;
        }
        route(socket).onError(socket, ex);
    }

    @Override
    public void onStart() {
        log.info("Doodle Room server started on port {} (/draw and /pictionary)", getPort());
    }

    public static void main(String[] args) {
        String envPort = System.getenv("PORT");
        int port = envPort != null ? Integer.parseInt(envPort) : 8080;
        EventSink events = EventSink.fromEnvironment();
        DoodleRoomServer server = new DoodleRoomServer(port, events);
        server.start();

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                log.info("Shutting down Doodle Room server...");
                server.stop(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                events.close();
            }
        }));
    }
}
