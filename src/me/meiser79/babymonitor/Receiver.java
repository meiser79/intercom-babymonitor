// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URLEncoder;
import java.util.Map;

/**
 * This kiosk listening to another one's room, as the app does: one room at a time. The room's
 * plugin gates it, so what arrives plays. The link comes back by itself; the alarm sounds when the
 * room's plugin stops, its microphone pauses, or a link that was up stays lost, and it sounds until
 * someone stops it. Talking back sends this kiosk's microphone into the room while it is held.
 */
final class Receiver {
    /** What the receiver needs from the plugin. */
    interface Sink {
        /** 80 ms of the room, 16 kHz PCM16. */
        void play(byte[] pcm);
        /** Something the indicator shows changed. */
        void changed();
        void log(String message);
    }

    /** Where a room's plugin is now, from mDNS, or null while it is not found. */
    interface Addresses {
        InetSocketAddress of(String room);

        /** Whether the room's plugin is set to Encrypt: then the link is TLS. */
        default boolean tls(String room) { return false; }

        /** Whether the room comes through the gateway's relay: then it is asked for as G.722. */
        default boolean relayed(String room) { return false; }
    }

    /** Why the alarm sounds. */
    static final String LOST = "lost";
    static final String STOPPED = "stopped";
    static final String MUTED = "muted";
    static final String PAUSED = "paused";

    static final long LOST_ALARM_MS = 20000;
    static final long RETRY_MS = 5000;
    static final int CONNECT_MS = 3000;
    /** The room's plugin pings every 15 seconds. */
    static final int READ_TIMEOUT_MS = 45000;
    /** Two seconds of voice may wait for a slow link; more drops. */
    static final int QUEUE_FRAMES = 25;

    private final Sink sink;
    private final Addresses addresses;
    private final Tokens.Clock clock;
    private final long lostAlarmMs;
    private final long retryMs;

    /** The room listened to, or an empty string. */
    private volatile String room = "";
    private volatile boolean linked;
    private volatile boolean gateOpen;
    /** Why the alarm sounds, or an empty string. */
    private volatile String alarm = "";
    private String key = "";
    private int session;
    private Thread worker;
    private Socket socket;
    /** The link's stream to the room while it is up. */
    private volatile OutputStream link;
    /**
     * Writes to the link in order, off the caller's thread: talking starts from a touch on the main
     * thread, where Android forbids the network.
     */
    private volatile java.util.concurrent.ThreadPoolExecutor writer;
    private volatile boolean talking;
    /** Where the link goes, while it is up. */
    private volatile InetSocketAddress linkedTo;
    /** The room moved: the next try goes at once, to where it is now. */
    private volatile boolean moved;
    /** G.722 both ways for a room through the gateway's relay, a quarter of the data; else null. */
    private volatile G722.Decoder decoder;
    private volatile G722.Encoder encoder;

    Receiver(Sink sink, Addresses addresses, Tokens.Clock clock) {
        this(sink, addresses, clock, LOST_ALARM_MS, RETRY_MS);
    }

    Receiver(Sink sink, Addresses addresses, Tokens.Clock clock, long lostAlarmMs, long retryMs) {
        this.sink = sink;
        this.addresses = addresses;
        this.clock = clock;
        this.lostAlarmMs = lostAlarmMs;
        this.retryMs = retryMs;
    }

    String room() { return room; }
    boolean linked() { return linked; }
    boolean gateOpen() { return gateOpen; }
    String alarm() { return alarm; }
    boolean talking() { return talking; }

    /** Starts or stops talking back, while the link is up; the room sends nothing meanwhile. */
    void talk(boolean on) {
        OutputStream o = link;
        if (on == talking || (on && o == null)) return;
        talking = on;
        if (o != null) send(o, WebSocket.TEXT, Json.obj("type", "talk", "on", on).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * The rooms' announcements changed. When the room listened to is somewhere else now, as a
     * phone that left the home network and comes through the gateway's relay, its link goes at
     * once and comes back there: the old one may stay silent for long before it breaks.
     */
    void roomsChanged() {
        String r = room;
        InetSocketAddress at = linkedTo;
        if (r.isEmpty() || at == null) return;
        InetSocketAddress now = addresses.of(r);
        if (now == null || now.equals(at)) return;
        Socket c;
        synchronized (this) { c = socket; }
        moved = true;
        sink.log(r + " moved to " + now.getHostString() + ":" + now.getPort());
        if (c != null) try { c.close(); } catch (IOException ignored) {}
    }

    /** 80 ms of this kiosk's microphone, 16 kHz PCM16, into the room while talking back. */
    void voice(byte[] pcm) {
        OutputStream o = link;
        java.util.concurrent.ThreadPoolExecutor w = writer;
        // Behind a slow link, new voice drops rather than piling up; talking on and off never does.
        if (talking && o != null && w != null && w.getQueue().size() < QUEUE_FRAMES) {
            G722.Encoder e = encoder;
            send(o, WebSocket.BINARY, e != null ? e.encode(pcm) : pcm);
        }
    }

    private void send(OutputStream o, int opcode, byte[] data) {
        java.util.concurrent.ThreadPoolExecutor w = writer;
        if (w == null) return;
        try {
            w.execute(() -> {
                try {
                    synchronized (o) { WebSocket.writeMasked(o, opcode, data); }
                } catch (IOException ignored) {
                    // The link broke; reading notices.
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException gone) {
            // The link went meanwhile.
        }
    }

    private static java.util.concurrent.ThreadPoolExecutor newWriter() {
        return new java.util.concurrent.ThreadPoolExecutor(1, 1, 0, java.util.concurrent.TimeUnit.MILLISECONDS,
            new java.util.concurrent.LinkedBlockingQueue<>(), r -> {
                Thread t = new Thread(r, "babymonitor-talk");
                t.setDaemon(true);
                return t;
            });
    }

    /**
     * Listens to [room] with the intercom key, signing as [from]; an empty room stops. The same room
     * and key go on as they are.
     */
    synchronized void listen(String room, String key, String from) {
        if (room.equals(this.room) && key.equals(this.key)) return;
        session++;
        closeSocket();
        if (worker != null) worker.interrupt();
        worker = null;
        this.room = room;
        this.key = key;
        link = null;
        talking = false;
        linked = false;
        gateOpen = false;
        alarm = "";
        if (!room.isEmpty() && !key.isEmpty()) {
            final int s = session;
            Thread t = new Thread(() -> run(s, room, key, from), "babymonitor-receive");
            t.setDaemon(true);
            worker = t;
            t.start();
        }
        sink.changed();
    }

    /** Someone heard the alarm. */
    void silence() {
        if (alarm.isEmpty()) return;
        alarm = "";
        sink.changed();
    }

    private synchronized boolean current(int s) { return s == session; }

    private void run(int s, String room, String key, String from) {
        boolean ever = false;
        long lostSince = 0;
        while (current(s)) {
            InetSocketAddress a = addresses.of(room);
            boolean byPlugin = false;
            boolean was = false;
            if (a != null) {
                Socket c = new Socket();
                try {
                    synchronized (this) {
                        if (s != session) return;
                        socket = c;
                    }
                    c.connect(a, CONNECT_MS);
                    c.setSoTimeout(READ_TIMEOUT_MS);
                    c.setTcpNoDelay(true);
                    Socket over = c;
                    if (addresses.tls(room)) {
                        javax.net.ssl.SSLSocket t = (javax.net.ssl.SSLSocket) Tls.anyCertificate()
                            .createSocket(c, a.getHostString(), a.getPort(), true);
                        t.startHandshake();
                        over = t;
                    }
                    InputStream in = over.getInputStream();
                    OutputStream out = over.getOutputStream();
                    String token = new Tokens(key, clock).issue(from);
                    boolean g722 = WebSocket.connect(in, out, a.getHostString() + ":" + a.getPort(),
                        "/babymonitor/listen?token=" + URLEncoder.encode(token, "UTF-8"),
                        addresses.relayed(room) ? G722.NAME : null);
                    decoder = g722 ? new G722.Decoder() : null;
                    encoder = g722 ? new G722.Encoder() : null;
                    if (!current(s)) return;
                    writer = newWriter();
                    linkedTo = a;
                    link = out;
                    linked = true;
                    was = true;
                    ever = true;
                    lostSince = 0;
                    sink.log("Listening to " + room);
                    sink.changed();
                    byPlugin = read(s, in, out);
                } catch (Exception e) {
                    // Not reachable, refused, or the link broke.
                } finally {
                    try { c.close(); } catch (IOException ignored) {}
                }
                link = null;
                linkedTo = null;
                java.util.concurrent.ThreadPoolExecutor w = writer;
                writer = null;
                if (w != null) w.shutdownNow();
                talking = false;
                if (!current(s)) return;
                linked = false;
                gateOpen = false;
                if (ever && byPlugin) raise(STOPPED);
                else if (was) lostSince = clock.now();
                sink.changed();
            }
            if (lostSince > 0 && clock.now() - lostSince >= lostAlarmMs) {
                lostSince = 0;
                raise(LOST);
                sink.changed();
            }
            if (moved) {
                moved = false;
                continue;
            }
            try {
                Thread.sleep(retryMs);
            } catch (InterruptedException e) {
                if (!current(s)) return;
            }
        }
    }

    /** The room's messages until the link goes; true when its plugin closed it. */
    private boolean read(int s, InputStream in, OutputStream out) throws IOException {
        while (current(s)) {
            WebSocket.Message m = WebSocket.readFromServer(in);
            switch (m.opcode) {
                case WebSocket.TEXT: text(Json.parse(m.text())); break;
                case WebSocket.BINARY: {
                    G722.Decoder d = decoder;
                    sink.play(d != null ? d.decode(m.data) : m.data);
                    break;
                }
                case WebSocket.PING:
                    synchronized (out) { WebSocket.writeMasked(out, WebSocket.PONG, m.data); }
                    break;
                case WebSocket.CLOSE: return true;
                default: break;
            }
        }
        return false;
    }

    private void text(Map<String, Object> m) {
        Object type = m.get("type");
        if ("gate".equals(type)) {
            gateOpen = Boolean.TRUE.equals(m.get("open"));
            sink.changed();
        } else if ("paused".equals(type)) {
            raise("muted".equals(m.get("reason")) ? MUTED : PAUSED);
            sink.changed();
        }
    }

    private void raise(String reason) {
        if (alarm.isEmpty()) alarm = reason;
    }

    private synchronized void closeSocket() {
        if (socket != null) try { socket.close(); } catch (IOException ignored) {}
        socket = null;
    }
}
