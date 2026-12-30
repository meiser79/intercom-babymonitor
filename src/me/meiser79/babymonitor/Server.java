// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The baby monitor's server: {@code GET /babymonitor/identity} and the WebSocket
 * {@code /babymonitor/listen}. Each listener has a gate of its own; the room reaches it only while
 * that gate is open, or always if it asks for that.
 */
final class Server {
    /** What the server needs from the plugin. */
    interface Room {
        /** The intercom key as it is now, or an empty string. */
        String key();
        /** The number of listeners changed. */
        void listeners(int count);
        /** A listener started or stopped talking back. */
        void talking(boolean on);
        /** 80 ms of a listener's voice, 16 kHz PCM16. */
        void talk(byte[] pcm);
        /** Whether any listener's gate is open: the room makes a sound. */
        void sound(boolean on);
        void log(String message);
    }

    static final String VERSION = "1";
    static final int MAX_LISTENERS = 8;
    /** About a second of room before the gate opens, so the first cry is not cut off. */
    static final int PRE_ROLL_FRAMES = 12;
    /** Levels twice a second: every sixth frame of 80 ms. */
    static final int LEVEL_EVERY = 6;
    /** Frames waiting for a slow listener; older ones are dropped beyond this. */
    static final int QUEUE_FRAMES = 50;
    static final int PING_MS = 15000;
    /** Without anything from a listener for this long, its socket is closed. */
    static final int READ_TIMEOUT_MS = 45000;

    private final Room room;
    private final Tokens.Clock clock;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    /** One for all listeners: they hear the same room. Only the microphone thread uses it. */
    private final Loudness loudness = new Loudness();

    /** The most the room is raised for listeners, from the kiosk's settings. */
    void setRoomGainDb(int db) {
        loudness.setMaxDb(db);
    }
    private final Map<String, Long> probes = new HashMap<>();
    private final AtomicInteger handshakes = new AtomicInteger();
    private ServerSocket socket;
    private volatile boolean running;
    private volatile boolean secure;
    private volatile String paused;
    private volatile Listener talker;
    /** Whether any gate was open after the last frame, as the room was told. */
    private boolean sound;
    private Tokens tokens;
    private String tokensKey;

    Server(Room room, Tokens.Clock clock) {
        this.room = room;
        this.clock = clock;
    }

    /** Opens the port, on all interfaces or only on loopback for tests. */
    synchronized void start(int port, boolean loopbackOnly) throws IOException {
        start(port, loopbackOnly, null);
    }

    /** Opens the port with TLS when [tls] is given: listeners connect encrypted only. */
    synchronized void start(int port, boolean loopbackOnly, javax.net.ssl.SSLServerSocketFactory tls) throws IOException {
        stop();
        ServerSocket s = tls != null ? tls.createServerSocket() : new ServerSocket();
        secure = tls != null;
        s.setReuseAddress(true);
        s.bind(loopbackOnly ? new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), port) : new java.net.InetSocketAddress(port));
        socket = s;
        running = true;
        Thread t = new Thread(() -> acceptLoop(s), "babymonitor-accept");
        t.setDaemon(true);
        t.start();
    }

    synchronized int port() { return socket == null ? -1 : socket.getLocalPort(); }

    synchronized void stop() {
        running = false;
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) {}
            socket = null;
        }
        for (Listener l : listeners) l.close(1001, "stopped");
        listeners.clear();
    }

    int listenerCount() { return listeners.size(); }

    boolean anyGateOpen() {
        for (Listener l : listeners) if (l.gate.isOpen()) return true;
        return false;
    }

    /** One frame of the room from the microphone thread. Never blocks. */
    void feed(byte[] pcm) {
        if (talker != null) return;
        if (listeners.isEmpty()) return;
        byte[] loud = loudness.apply(pcm);
        for (Listener l : listeners) l.feed(pcm, loud);
        sound();
    }

    /** Tells the room when the sound starts or ends, by any listener's gate. */
    private void sound() {
        boolean now = anyGateOpen();
        synchronized (this) {
            if (now == sound) return;
            sound = now;
        }
        room.sound(now);
    }


    /** Microphone delivery stopped, with a reason for the listeners, or null once it is back. */
    void paused(String reason) {
        if (reason == null ? paused == null : reason.equals(paused)) return;
        paused = reason;
        String msg = reason == null ? Json.obj("type", "resumed") : Json.obj("type", "paused", "reason", reason);
        for (Listener l : listeners) l.text(msg);
    }

    private synchronized Tokens tokens(String key) {
        if (tokens == null || !key.equals(tokensKey)) {
            tokens = new Tokens(key, clock);
            tokensKey = key;
        }
        return tokens;
    }

    private void acceptLoop(ServerSocket s) {
        while (running && !s.isClosed()) {
            try {
                Socket c = s.accept();
                if (handshakes.incrementAndGet() > 16) {
                    handshakes.decrementAndGet();
                    c.close();
                    continue;
                }
                Thread t = new Thread(() -> {
                    try { handle(c); } finally { handshakes.decrementAndGet(); }
                }, "babymonitor-http");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running && !s.isClosed()) room.log("Accept failed: " + e.getMessage());
            }
        }
    }

    private void handle(Socket c) {
        boolean kept = false;
        try {
            c.setSoTimeout(5000);
            c.setTcpNoDelay(true);
            InputStream in = c.getInputStream();
            OutputStream out = c.getOutputStream();
            WebSocket.Request r = WebSocket.readRequest(in);
            if (!"GET".equals(r.method)) {
                WebSocket.respond(out, 405, "Method Not Allowed", null);
            } else if ("/babymonitor/identity".equals(r.path)) {
                if (!probe(c.getInetAddress().getHostAddress())) WebSocket.respond(out, 429, "Too Many Requests", null);
                else WebSocket.respond(out, 200, "OK", Json.obj("version", VERSION, "key", Tokens.keyId(room.key()), "listeners", listeners.size(), "tls", secure));
            } else if ("/babymonitor/listen".equals(r.path)) {
                String key = room.key();
                String from = r.wantsUpgrade() ? tokens(key).verify(r.query.get("token")) : null;
                if (from == null) WebSocket.respond(out, 403, "Forbidden", null);
                else if (listeners.size() >= MAX_LISTENERS) WebSocket.respond(out, 503, "Service Unavailable", null);
                else {
                    boolean g722 = r.offers(G722.NAME);
                    WebSocket.accept(out, r, g722 ? G722.NAME : null);
                    c.setSoTimeout(READ_TIMEOUT_MS);
                    Listener l = new Listener(c, in, out, from, g722);
                    listeners.add(l);
                    kept = true;
                    room.log("Listening: " + from);
                    room.listeners(listeners.size());
                    l.start();
                }
            } else {
                WebSocket.respond(out, 404, "Not Found", null);
            }
        } catch (IOException e) {
            // A client that went away or sent nonsense.
        } finally {
            if (!kept) try { c.close(); } catch (IOException ignored) {}
        }
    }

    private synchronized boolean probe(String address) {
        long now = clock.now();
        for (Iterator<Long> it = probes.values().iterator(); it.hasNext(); ) if (it.next() < now - 1000) it.remove();
        if (probes.containsKey(address) || probes.size() > 256) return false;
        probes.put(address, now);
        return true;
    }

    private void gone(Listener l) {
        if (listeners.remove(l)) {
            room.log("Stopped listening: " + l.from);
            room.listeners(listeners.size());
            sound();
        }
        if (talker == l) {
            talker = null;
            room.talking(false);
        }
    }

    /** One listener: its gate, what waits to be sent to it, and its two threads. */
    final class Listener {
        final VoxGate gate = new VoxGate();
        final String from;
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final ArrayDeque<Object> queue = new ArrayDeque<>();
        private final ArrayDeque<byte[]> preRoll = new ArrayDeque<>();
        private volatile boolean always;
        private volatile boolean levels;
        private volatile boolean closed;
        private boolean wasOpen;
        private int frames;
        /** G.722 for a listener that asked for it, as one far away through a relay; else null. */
        private final G722.Encoder encoder;
        private final G722.Decoder decoder;

        Listener(Socket socket, InputStream in, OutputStream out, String from, boolean g722) {
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.from = from;
            encoder = g722 ? new G722.Encoder() : null;
            decoder = g722 ? new G722.Decoder() : null;
        }

        void start() {
            text(Json.obj("type", "hello", "version", VERSION, "codec", encoder != null ? "g722" : "pcm16",
                "aboveFloorDb", gate.aboveFloorDb()));
            String p = paused;
            if (p != null) text(Json.obj("type", "paused", "reason", p));
            Thread w = new Thread(this::writeLoop, "babymonitor-send");
            w.setDaemon(true);
            w.start();
            Thread r = new Thread(this::readLoop, "babymonitor-read");
            r.setDaemon(true);
            r.start();
        }

        /**
         * Runs on the microphone thread: the gate on the room as it is, then the audio raised to be
         * heard, and messages, into the queue.
         */
        void feed(byte[] pcm, byte[] loud) {
            boolean open = gate.feed(pcm);
            if (open != wasOpen) {
                wasOpen = open;
                text(Json.obj("type", "gate", "open", open));
            }
            if (open || always) {
                synchronized (queue) {
                    while (!preRoll.isEmpty()) enqueue(coded(preRoll.poll()));
                }
                send(loud);
            } else {
                preRoll.add(loud);
                if (preRoll.size() > PRE_ROLL_FRAMES) preRoll.poll();
            }
            if (levels && ++frames % LEVEL_EVERY == 0) {
                text(Json.obj("type", "level", "db", gate.levelDb(), "floor", gate.floorDb(), "threshold", gate.thresholdDb(), "open", open));
            }
        }

        void text(String json) {
            synchronized (queue) {
                queue.add(json);
                queue.notifyAll();
            }
        }

        private void send(byte[] pcm) {
            synchronized (queue) {
                enqueue(coded(pcm));
                queue.notifyAll();
            }
        }

        /** The frame as this listener takes it; coded in the order it is sent, as G.722 needs. */
        private byte[] coded(byte[] pcm) {
            return encoder == null ? pcm : encoder.encode(pcm);
        }

        private void enqueue(byte[] pcm) {
            int audio = 0;
            for (Object o : queue) if (o instanceof byte[]) audio++;
            if (audio >= QUEUE_FRAMES) {
                for (Iterator<Object> it = queue.iterator(); it.hasNext(); ) {
                    if (it.next() instanceof byte[]) { it.remove(); break; }
                }
            }
            queue.add(pcm);
        }

        private void writeLoop() {
            long lastPing = clock.now();
            try {
                while (!closed) {
                    Object next;
                    synchronized (queue) {
                        if (queue.isEmpty()) queue.wait(1000);
                        next = queue.poll();
                    }
                    if (next instanceof String) write(WebSocket.TEXT, ((String) next).getBytes(StandardCharsets.UTF_8));
                    else if (next instanceof byte[]) write(WebSocket.BINARY, (byte[]) next);
                    if (clock.now() - lastPing >= PING_MS) {
                        lastPing = clock.now();
                        write(WebSocket.PING, new byte[0]);
                    }
                }
            } catch (Exception e) {
                close(1011, "");
            }
        }

        private void readLoop() {
            try {
                while (!closed) {
                    WebSocket.Message m = WebSocket.read(in);
                    switch (m.opcode) {
                        case WebSocket.TEXT: command(Json.parse(m.text())); break;
                        case WebSocket.BINARY:
                            if (talker == this) room.talk(decoder == null ? m.data : decoder.decode(m.data));
                            break;
                        case WebSocket.PING: write(WebSocket.PONG, m.data); break;
                        case WebSocket.CLOSE: close(1000, ""); return;
                        default: break;
                    }
                }
            } catch (SocketTimeoutException e) {
                close(1001, "timeout");
            } catch (Exception e) {
                close(1002, "");
            }
        }

        private void command(Map<String, Object> m) {
            Object type = m.get("type");
            if ("gate".equals(type)) {
                if (m.get("aboveFloorDb") instanceof Number) gate.setAboveFloorDb(((Number) m.get("aboveFloorDb")).doubleValue());
                if (m.get("always") instanceof Boolean) always = (Boolean) m.get("always");
            } else if ("levels".equals(type)) {
                levels = Boolean.TRUE.equals(m.get("on"));
            } else if ("talk".equals(type)) {
                boolean on = Boolean.TRUE.equals(m.get("on"));
                synchronized (Server.this) {
                    if (on && talker == null) {
                        talker = this;
                        room.talking(true);
                    } else if (!on && talker == this) {
                        talker = null;
                        room.talking(false);
                    }
                }
            }
        }

        private void write(int opcode, byte[] data) throws IOException {
            synchronized (out) {
                WebSocket.write(out, opcode, data);
            }
        }

        void close(int code, String reason) {
            if (closed) return;
            closed = true;
            try {
                byte[] r = reason.getBytes(StandardCharsets.UTF_8);
                byte[] body = new byte[2 + r.length];
                body[0] = (byte) (code >> 8);
                body[1] = (byte) code;
                System.arraycopy(r, 0, body, 2, r.length);
                socket.setSoTimeout(1000);
                write(WebSocket.CLOSE, body);
            } catch (Exception ignored) {
                // Already gone.
            }
            try { socket.close(); } catch (IOException ignored) {}
            synchronized (queue) { queue.notifyAll(); }
            gone(this);
        }
    }
}
