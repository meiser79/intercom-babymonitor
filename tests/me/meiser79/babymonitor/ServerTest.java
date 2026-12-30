// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public final class ServerTest {
    static final class Room implements Server.Room {
        volatile String key = "secret";
        volatile int listeners;
        volatile boolean talking;
        final List<byte[]> talked = Collections.synchronizedList(new ArrayList<>());
        public String key() { return key; }
        public void listeners(int count) { listeners = count; }
        public void talking(boolean on) { talking = on; }
        volatile boolean sound;
        volatile int soundChanges;
        public void talk(byte[] pcm) { talked.add(pcm); }
        public void sound(boolean on) { sound = on; soundChanges++; }
        public void log(String message) {}
    }

    /** A WebSocket client, enough for the test. */
    static final class Client {
        final Socket s;
        final DataInputStream in;
        final OutputStream out;
        final String status;
        final String head;

        Client(int port, String path) throws Exception {
            this(port, path, null);
        }

        Client(int port, String path, String protocol) throws Exception {
            s = new Socket("127.0.0.1", port);
            s.setSoTimeout(5000);
            in = new DataInputStream(s.getInputStream());
            out = s.getOutputStream();
            out.write(("GET " + path + " HTTP/1.1\r\nHost: x\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n"
                + (protocol == null ? "" : "Sec-WebSocket-Protocol: " + protocol + "\r\n") + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
            head = head(in);
            status = head.substring(9, 12);
            if (status.equals("101")) assert head.contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=") : head;
        }

        static String head(InputStream in) throws Exception {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            while (!b.toString("ISO-8859-1").endsWith("\r\n\r\n")) b.write(in.read());
            return b.toString("ISO-8859-1");
        }

        void send(int opcode, byte[] data) throws Exception {
            ByteArrayOutputStream f = new ByteArrayOutputStream();
            f.write(0x80 | opcode);
            if (data.length < 126) f.write(0x80 | data.length);
            else { f.write(0x80 | 126); f.write(data.length >> 8); f.write(data.length); }
            byte[] mask = {1, 2, 3, 4};
            f.write(mask);
            for (int i = 0; i < data.length; i++) f.write(data[i] ^ mask[i & 3]);
            out.write(f.toByteArray());
            out.flush();
        }

        void text(String json) throws Exception { send(1, json.getBytes(StandardCharsets.UTF_8)); }

        /** The next text or binary message, skipping pings. Returns a String or a byte[]. */
        Object next() throws Exception {
            while (true) {
                int b0 = in.readUnsignedByte();
                int len = in.readUnsignedByte() & 0x7f;
                if (len == 126) len = in.readUnsignedShort();
                byte[] data = new byte[len];
                in.readFully(data);
                int op = b0 & 0x0f;
                if (op == 1) return new String(data, StandardCharsets.UTF_8);
                if (op == 2) return data;
                if (op == 8) return "close";
            }
        }

        /** The next text message of a type, skipping others. */
        Map<String, Object> next(String type) throws Exception {
            while (true) {
                Object m = next();
                if (m instanceof String && !"close".equals(m)) {
                    Map<String, Object> j = Json.parse((String) m);
                    if (type.equals(j.get("type"))) return j;
                }
                assert !"close".equals(m) : "closed while waiting for " + type;
            }
        }
    }

    static String get(int port, String path) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(5000);
            s.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: x\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            InputStream in = s.getInputStream();
            for (int c; (c = in.read()) >= 0; ) b.write(c);
            return b.toString("UTF-8");
        }
    }

    static void waitFor(java.util.function.BooleanSupplier ok) throws Exception {
        for (int i = 0; i < 200 && !ok.getAsBoolean(); i++) Thread.sleep(10);
        assert ok.getAsBoolean();
    }

    public static void main(String[] args) throws Exception {
        Room room = new Room();
        long[] now = {System.currentTimeMillis()};
        Server server = new Server(room, () -> now[0]);
        server.start(0, true);
        int port = server.port();
        Tokens signer = new Tokens("secret", () -> now[0]);

        // The identity shows the key's id, at most once a second per client.
        String id = get(port, "/babymonitor/identity");
        assert id.startsWith("HTTP/1.1 200") && id.contains("\"key\":\"2bb80d53\"") && id.contains("\"listeners\":0") : id;
        assert get(port, "/babymonitor/identity").startsWith("HTTP/1.1 429");
        now[0] += 1500;
        assert get(port, "/babymonitor/identity").startsWith("HTTP/1.1 200");
        assert get(port, "/elsewhere").startsWith("HTTP/1.1 404");

        // Listening needs a token signed with the intercom key.
        assert new Client(port, "/babymonitor/listen?token=nonsense").status.equals("403");
        String bad = TokensTest.token(new Tokens("other", () -> now[0]), "babymonitor", "Listener", now[0] + 60000);
        assert new Client(port, "/babymonitor/listen?token=" + bad).status.equals("403");

        Client c = new Client(port, "/babymonitor/listen?token=" + TokensTest.token(signer, "babymonitor", "Listener", now[0] + 60000));
        assert c.status.equals("101");
        Map<String, Object> hello = c.next("hello");
        assert "pcm16".equals(hello.get("codec"));
        assert !c.head.contains("Sec-WebSocket-Protocol");
        waitFor(() -> room.listeners == 1);

        // A quiet room sends nothing; levels come only once asked for.
        for (int i = 0; i < 125; i++) server.feed(VoxGateTest.frame(-70));
        c.text("{\"type\":\"levels\",\"on\":true}");
        Thread.sleep(100);
        for (int i = 0; i < 6; i++) server.feed(VoxGateTest.frame(-70));
        Map<String, Object> level = c.next("level");
        assert Boolean.FALSE.equals(level.get("open"));
        c.text("{\"type\":\"levels\",\"on\":false}");
        Thread.sleep(100);

        // A cry opens the gate, and the room arrives with the second before it.
        for (int i = 0; i < 3; i++) server.feed(VoxGateTest.frame(-25));
        Object m;
        do m = c.next(); while (m instanceof String && !((String) m).contains("\"gate\""));
        assert ((String) m).contains("\"open\":true") : m;
        int audio = 0;
        for (int i = 0; i < Server.PRE_ROLL_FRAMES + 1; i++) {
            Object a = c.next();
            if (a instanceof byte[]) { assert ((byte[]) a).length == 2560; audio++; }
        }
        assert audio == Server.PRE_ROLL_FRAMES + 1 : audio;
        // The room hears of the sound once, not at every frame.
        assert room.sound && room.soundChanges == 1;

        // Talking back reaches the room, and the room is not sent meanwhile.
        c.text("{\"type\":\"talk\",\"on\":true}");
        waitFor(() -> room.talking);
        c.send(2, new byte[2560]);
        waitFor(() -> room.talked.size() == 1);
        c.text("{\"type\":\"talk\",\"on\":false}");
        waitFor(() -> !room.talking);

        // A pause of the kiosk's microphone reaches the listener.
        server.paused("muted");
        assert "muted".equals(c.next("paused").get("reason"));
        server.paused(null);
        c.next("resumed");

        // A token is taken once.
        String once = TokensTest.token(signer, "babymonitor", "Tablet", now[0] + 60000);
        Client second = new Client(port, "/babymonitor/listen?token=" + once);
        assert second.status.equals("101");
        waitFor(() -> room.listeners == 2);
        assert new Client(port, "/babymonitor/listen?token=" + once).status.equals("403");

        // A listener far away asks for G.722: a quarter of the bytes, and its voice decoded back.
        Client far = new Client(port, "/babymonitor/listen?token=" + TokensTest.token(signer, "babymonitor", "Away", now[0] + 60000),
            "intercom-g722");
        assert far.status.equals("101") && far.head.contains("Sec-WebSocket-Protocol: intercom-g722") : far.head;
        Map<String, Object> farHello = far.next("hello");
        assert "g722".equals(farHello.get("codec"));
        waitFor(() -> room.listeners == 3);
        far.text("{\"type\":\"gate\",\"always\":true}");
        Thread.sleep(100);
        server.feed(VoxGateTest.frame(-30));
        Object coded;
        do coded = far.next(); while (!(coded instanceof byte[]));
        assert ((byte[]) coded).length == 640 : ((byte[]) coded).length;
        far.text("{\"type\":\"talk\",\"on\":true}");
        waitFor(() -> room.talking);
        int before = room.talked.size();
        far.send(2, new byte[640]);
        waitFor(() -> room.talked.size() == before + 1);
        assert room.talked.get(before).length == 2560;
        far.text("{\"type\":\"talk\",\"on\":false}");
        waitFor(() -> !room.talking);
        far.send(8, new byte[] {3, (byte) 232});
        waitFor(() -> room.listeners == 2);

        // Leaving and stopping count the listeners down.
        second.send(8, new byte[] {3, (byte) 232});
        waitFor(() -> room.listeners == 1);
        server.stop();
        waitFor(() -> room.listeners == 0);
        // With nobody listening, nobody hears a sound.
        waitFor(() -> !room.sound);
        System.out.println("ServerTest passed");
    }
}
