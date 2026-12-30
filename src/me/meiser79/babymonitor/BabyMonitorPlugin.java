// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;
import java.util.HashMap;
import java.util.Map;
import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.KsTheme;
import me.jxl.kiosk.plugins.MicrophoneFrame;
import me.jxl.kiosk.plugins.OverlayFactory;
import me.jxl.kiosk.plugins.OverlaySpec;
import me.jxl.kiosk.plugins.PluginHost;

/**
 * Lets listeners on the network hear this kiosk's room as a baby monitor, without an intercom
 * call: the microphone stays a plugin tap, so the screensaver, Now Playing and the music stay. The
 * kiosk can listen to another kiosk's room too, one at a time.
 */
public final class BabyMonitorPlugin implements KioskPlugin, Server.Room, Receiver.Sink {
    static final int DEFAULT_PORT = 2360;
    /** No frame for this long while someone listens: the kiosk paused its microphone. */
    static final long SILENT_MS = 2000;
    /** How often a microphone that failed is tried again. */
    static final long RETRY_MS = 10000;
    private static final String OVERLAY = "listening";
    /** The entities' keys in Home Assistant. */
    private static final String SOUND = "sound";
    private static final String LISTENERS = "listeners";
    private static final String LISTEN_TO = "listen_to";
    /** The overlay of the room this kiosk listens to. */
    private static final String RECEIVING = "receiving";
    /** The list of rooms the command Listen opens without a room. */
    private static final String PICKER = "picker";
    /** The room gain to start with: half of the most, as the plugin's 24 dB were too loud on some kiosks. */
    static final int ROOM_GAIN_DB = 12;
    /** The height of both indicators: the Talk button's 44 dp and the room's 8 dp around it. */
    private static final int INDICATOR_DP = 60;
    /** The setting's and the select's choice for listening to no room. */
    static final String OFF = "off";
    private static final String OFF_LABEL = "Off";
    /** The same each time: other metadata would make Home Assistant connect anew. */
    private static final Map<String, Object> COUNT = new HashMap<>();
    static {
        COUNT.put("stateClass", "measurement");
        COUNT.put("accuracyDecimals", 0);
    }
    /** How listeners on the network and the Intercom Gateway find the plugin's port. */
    static final String SERVICE = "_intercom-bm._tcp";

    private PluginHost host;
    private Server server;
    private volatile boolean allow;
    /** Whether listeners connect with TLS, as Encrypt is set. */
    private volatile boolean encrypt;
    private volatile int port = DEFAULT_PORT;
    private volatile String key = "";
    private volatile boolean micOpen;
    private volatile long lastFrame;
    private volatile long micFailedAt;
    private volatile boolean muted;
    private volatile Thread watchdog;
    private AudioTrack speaker;
    /** How loud a listener's voice plays, 0 to 100 % of the kiosk's volume. */
    private volatile int talkVolume = 50;
    private NsdManager.RegistrationListener announced;
    /** This kiosk's name, as in Kiosk Satellite's settings; it names the room to others. */
    private volatile String name = "";
    private Discovery discovery;
    private Receiver receiver;
    /** The room this kiosk listens to, or an empty string. */
    private volatile String listenTo = "";
    /** The words shown on the kiosk, in the language of the settings. */
    private volatile Texts texts = Texts.of(Texts.ENGLISH);
    /** How loud a room listened to plays, 0 to 100 % of the kiosk's volume. */
    private volatile int listenVolume = 100;
    private AudioTrack roomPlayer;
    private Thread alarmTone;
    /** The talk button on the indicator is held. */
    private volatile boolean talkingBack;

    @Override
    public void start(PluginHost host, Map<String, Object> settings) throws Exception {
        this.host = host;
        server = new Server(this, System::currentTimeMillis);
        receiver = new Receiver(this, new Receiver.Addresses() {
            @Override public java.net.InetSocketAddress of(String room) { return discovery.address(room); }
            @Override public boolean tls(String room) { return discovery.tls(room); }
            @Override public boolean relayed(String room) { return discovery.relayed(room); }
        }, System::currentTimeMillis);
        // A context of its own has an NsdManager of its own: a client Kiosk Satellite's resolves do not hold up.
        Context own = host.applicationContext().createConfigurationContext(host.applicationContext().getResources().getConfiguration());
        discovery = new Discovery((NsdManager) own.getSystemService(Context.NSD_SERVICE), this::roomsChanged);
        discovery.start();
        try {
            host.executeCommand("getDeviceInfo", new HashMap<>(), (ok, data, error) -> {
                if (ok && data instanceof Map && ((Map<?, ?>) data).get("name") instanceof String) named((String) ((Map<?, ?>) data).get("name"));
            });
        } catch (RuntimeException e) {
            // An older Kiosk Satellite: the room keeps the plugin's name.
        }
        try {
            host.subscribe("wakeword.state");
        } catch (RuntimeException e) {
            // Without Voice Satellite there is no mute to tell apart.
        }
        configure(settings);
        host.publishBinarySensor(SOUND, "Sound", "sound", false);
        host.publishSensor(LISTENERS, "Listeners", COUNT, 0.0);
        roomsChanged();
    }

    @Override
    public void configure(Map<String, Object> settings) throws Exception {
        boolean newAllow = Boolean.TRUE.equals(settings.get("allow"));
        boolean newEncrypt = Boolean.TRUE.equals(settings.get("encrypt"));
        Object p = settings.get("port");
        int newPort = p instanceof Number ? ((Number) p).intValue() : DEFAULT_PORT;
        Object k = settings.get("key");
        // A new key applies to the next listener; those already listening stay.
        key = k instanceof String ? ((String) k).trim() : "";
        Object rg = settings.get("roomGain");
        roomGainDb = rg instanceof Number ? Math.max(0, Math.min(Loudness.MAX_DB, ((Number) rg).intValue())) : ROOM_GAIN_DB;
        server.setRoomGainDb(roomGainDb);
        Object v = settings.get("talkVolume");
        talkVolume = v instanceof Number ? Math.max(0, Math.min(100, ((Number) v).intValue())) : 50;
        talkVolumeChanged();
        Object l = settings.get("listenTo");
        listenTo = l instanceof String && !OFF.equals(l) ? ((String) l).trim() : "";
        Texts newTexts = Texts.of(settings.get("language"));
        boolean newLanguage = !newTexts.same(texts);
        texts = newTexts;
        Object lv = settings.get("listenVolume");
        listenVolume = lv instanceof Number ? Math.max(0, Math.min(100, ((Number) lv).intValue())) : 100;
        synchronized (this) {
            if (roomPlayer != null) roomPlayer.setVolume(gain(listenVolume));
        }
        receiver.listen(listenTo, key, from());
        roomsChanged();
        if (newLanguage) {
            // What shows already takes the new words.
            if (indicatorShown) showIndicator();
            if (!receiver.room().isEmpty()) changed();
        }
        if (newAllow == allow && newPort == port && newEncrypt == encrypt
            && (server.port() > 0) == (newAllow && !key.isEmpty())) return;
        allow = newAllow;
        encrypt = newEncrypt;
        port = newPort;
        // Opening the port can take a moment; configure must return within three seconds.
        new Thread(this::apply, "babymonitor-config").start();
    }

    private synchronized void apply() {
        unannounce();
        server.stop();
        if (!allow) {
            host.status("Off", false);
            return;
        }
        if (key().isEmpty()) {
            host.status("Paste the intercom key from Settings > Intercom.", true);
            return;
        }
        try {
            server.start(port, false, encrypt ? Tls.server() : null);
            announce(port);
            host.status("Waiting for listeners on port " + port + (encrypt ? " with TLS" : ""), false);
        } catch (Exception e) {
            host.status("Port " + port + " cannot be opened: " + e.getMessage(), true);
        }
    }

    /**
     * Listen: to the room a dashboard link names, as {@code ks://plugin/intercom-babymonitor/listen/Kids},
     * or else from a list of the kiosks found, as from the drawer, a gesture or Home Assistant.
     * Stop: stops listening.
     */
    @Override
    public void execute(String command, Map<String, Object> arguments) {
        if ("listen".equals(command)) {
            Object args = arguments.get("args");
            String room = args instanceof java.util.List && !((java.util.List<?>) args).isEmpty()
                && ((java.util.List<?>) args).get(0) instanceof String ? ((String) ((java.util.List<?>) args).get(0)).trim() : "";
            if (room.isEmpty()) showPicker();
            else listenTo(room);
        } else if ("stop".equals(command)) {
            listenTo("");
        }
    }

    /** A card in the middle with the kiosks found; a touch on one listens to it, one outside closes it. */
    private synchronized void showPicker() {
        final java.util.List<String> rooms = discovery.rooms();
        pickerRooms = rooms;
        final String current = listenTo;
        // A fixed width, so the text wraps instead of running off the card.
        host.showOverlay(PICKER, OverlaySpec.at(OverlaySpec.CENTER).size(360, OverlaySpec.WRAP).onTop(true).touchable(true).closeOnOutsideTouch(true)
            .enter(OverlaySpec.FADE).exit(OverlaySpec.FADE), new OverlayFactory() {
                @Override public View create(Context context, KsTheme theme) {
                    android.widget.LinearLayout card = new android.widget.LinearLayout(context);
                    card.setOrientation(android.widget.LinearLayout.VERTICAL);
                    card.setBackground(theme.raisedCard());
                    card.setPadding(theme.px(20), theme.px(20), theme.px(20), theme.px(12));
                    TextView title = new TextView(context);
                    title.setText(texts.get(Texts.LISTEN_TO));
                    theme.styleText(title, 22, 600, "onSurface");
                    title.setPadding(theme.px(4), 0, 0, theme.px(12));
                    card.addView(title);
                    if (rooms.isEmpty()) {
                        TextView none = new TextView(context);
                        none.setText(texts.get(Texts.NO_ROOM));
                        theme.styleText(none, 16, 400, "onSurfaceVariant");
                        none.setPadding(theme.px(4), 0, theme.px(4), theme.px(12));
                        card.addView(none);
                    }
                    for (String room : rooms) {
                        TextView row = new TextView(context);
                        row.setText(room);
                        row.setBackground(theme.tappableRow(room.equals(current)));
                        theme.styleText(row, 18, 500, "onSurface");
                        row.setGravity(Gravity.CENTER_VERTICAL);
                        row.setMinHeight(theme.px(52));
                        row.setPadding(theme.px(16), 0, theme.px(16), 0);
                        Drawable pacifier = new Pacifier(theme.color("primary"));
                        besideText(row, pacifier, theme.px(24));
                        row.setCompoundDrawablePadding(theme.px(12));
                        row.setOnClickListener(v -> {
                            closePicker();
                            listenTo(room);
                        });
                        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
                        lp.bottomMargin = theme.px(6);
                        card.addView(row, lp);
                    }
                    TextView close = new TextView(context);
                    close.setText(texts.get(current.isEmpty() ? Texts.CANCEL : Texts.STOP_LISTENING));
                    theme.stylePill(close, false);
                    close.setOnClickListener(v -> {
                        closePicker();
                        if (!current.isEmpty()) listenTo("");
                    });
                    android.widget.LinearLayout.LayoutParams cp = new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
                    cp.gravity = Gravity.END;
                    cp.topMargin = theme.px(6);
                    card.addView(close, cp);
                    return card;
                }
            });
    }

    @Override
    public void onEvent(String event, Map<String, Object> payload) {
        if ("ks.wakeword.state".equals(event)) muted = Boolean.TRUE.equals(payload.get("muted"));
        else if ("overlay.closed".equals(event) && PICKER.equals(payload.get("key"))) {
            synchronized (this) { pickerRooms = null; }
        }
        else if (("select." + LISTEN_TO).equals(event) && payload.get("option") instanceof String)
            listenTo(OFF_LABEL.equals(payload.get("option")) ? "" : (String) payload.get("option"));
        else if ("settings.choices".equals(event) && payload.get("run") instanceof String) {
            // The kiosks are watched all along; the list is as fresh as it gets.
            roomsChanged();
            int n = discovery.rooms().size();
            host.setupResult((String) payload.get("run"), "success", n == 1 ? "1 kiosk found" : n + " kiosks found");
        }
    }

    /** From Home Assistant: listens to the room, kept in the settings. */
    private void listenTo(String room) {
        Map<String, Object> saved = new HashMap<>();
        saved.put("listenTo", room.isEmpty() ? OFF : room);
        host.updateSettings(saved);
        listenTo = room;
        receiver.listen(room, key, from());
        roomsChanged();
    }

    /** Who this kiosk is to the room it listens to. */
    private String from() {
        return name.isEmpty() ? "kiosk" : "kiosk:" + name;
    }

    /** This kiosk's name arrived: it names the room in the announcement and is left out of the list. */
    private void named(String n) {
        String trimmed = n.trim();
        if (trimmed.isEmpty() || trimmed.equals(name)) return;
        name = trimmed;
        discovery.own(trimmed);
        if (announced != null) new Thread(() -> {
            synchronized (this) {
                if (announced == null) return;
                unannounce();
                announce(port);
            }
        }, "babymonitor-announce").start();
    }

    /**
     * The kiosks found or the choice changed: the setting's picker and Home Assistant's select list
     * them, with the room listened to even while it is not found.
     */
    /** The rooms the open list shows, or null while it is closed. */
    private java.util.List<String> pickerRooms;

    private synchronized void closePicker() {
        pickerRooms = null;
        host.hideOverlay(PICKER);
    }

    /** An open list follows the kiosks coming and going, as the setting does. */
    private synchronized void pickerFollows() {
        if (pickerRooms != null && !pickerRooms.equals(discovery.rooms())) showPicker();
    }

    private void roomsChanged() {
        if (receiver != null) receiver.roomsChanged();
        pickerFollows();
        java.util.List<String> rooms = discovery.rooms();
        String current = listenTo;
        if (!current.isEmpty() && !rooms.contains(current)) rooms.add(current);
        // Home Assistant takes at most 32 options, Off among them.
        if (rooms.size() > 31) rooms = rooms.subList(0, 31);
        String[] ids = new String[rooms.size() + 1];
        String[] labels = new String[rooms.size() + 1];
        ids[0] = OFF;
        labels[0] = OFF_LABEL;
        for (int i = 0; i < rooms.size(); i++) {
            ids[i + 1] = rooms.get(i);
            labels[i + 1] = rooms.get(i);
        }
        try {
            host.setSettingChoices("listenTo", ids, labels);
        } catch (RuntimeException ignored) {
            // An older Kiosk Satellite: the setting takes the name as typed.
        }
        host.publishSelect(LISTEN_TO, "Listen to", labels, current.isEmpty() ? OFF_LABEL : current);
    }

    @Override
    public void stop() {
        allow = false;
        unannounce();
        if (server != null) server.stop();
        closeMicrophone();
        if (receiver != null) receiver.listen("", "", "");
        if (discovery != null) discovery.stop();
        synchronized (this) {
            if (speaker != null) speaker.release();
            speaker = null;
            if (roomPlayer != null) roomPlayer.release();
            roomPlayer = null;
            if (alarmTone != null) alarmTone.interrupt();
            alarmTone = null;
        }
    }

    /** The intercom key pasted into the settings: Kiosk Satellite does not give plugins its own. */
    @Override
    public String key() {
        return key;
    }

    @Override
    public void listeners(int count) {
        host.publishSensor(LISTENERS, "Listeners", COUNT, (double) count);
        if (count > 0) {
            host.status(count == 1 ? "1 listener" : count + " listeners", false);
            microphoneWanted();
            showIndicator();
            startWatchdog();
        } else {
            host.status(allow ? "Waiting for listeners on port " + port : "Off", false);
            microphoneWanted();
            host.hideOverlay(OVERLAY);
        }
        // The room listened to moves below Baby monitor, or back up to the corner.
        boolean shown = count > 0;
        if (shown != indicatorShown) {
            indicatorShown = shown;
            Receiver r = receiver;
            if (r != null && !r.room().isEmpty()) changed();
        }
    }

    /** Whether Baby monitor shows in the top right, for the room listened to to go below it. */
    private volatile boolean indicatorShown;

    /**
     * The gain on this kiosk's voice while it talks back: its microphone after the echo canceller
     * is as quiet for a voice as for the room, and the room played it so softly that only the clicks
     * of starting and stopping were heard. New for each time, so it starts loud.
     */
    private volatile Loudness voice;
    /** How far this kiosk's microphone is raised at most, for its room and its voice alike. */
    private volatile int roomGainDb = ROOM_GAIN_DB;

    /** The microphone is open while anyone listens here or this kiosk talks back into a room. */
    private synchronized void microphoneWanted() {
        boolean want = server.listenerCount() > 0 || talkingBack;
        if (want && !micOpen) openMicrophone();
        else if (!want) closeMicrophone();
    }

    private void openMicrophone() {
        micOpen = true;
        lastFrame = System.currentTimeMillis();
        Map<String, Object> options = new HashMap<>();
        options.put("passive", false);
        host.openMicrophone(options, new PluginHost.MicrophoneListener() {
            @Override public void onFrame(MicrophoneFrame frame) {
                Loudness v = voice;
                if (talkingBack && v != null) receiver.voice(v.apply(frame.data()));
                lastFrame = System.currentTimeMillis();
                server.paused(null);
                server.feed(frame.data());
            }

            @Override public void onClosed(String reason) {
                if (!micOpen) return;
                micOpen = false;
                micFailedAt = System.currentTimeMillis();
                server.paused(reason);
            }
        });
    }

    private void closeMicrophone() {
        if (!micOpen) return;
        micOpen = false;
        try {
            host.closeMicrophone();
        } catch (RuntimeException ignored) {
            // Already closed with the plugin.
        }
    }

    /** Notices when frames stop while someone listens, and tries a failed microphone again. */
    private synchronized void startWatchdog() {
        if (watchdog != null) return;
        Thread t = new Thread(() -> {
            try {
                while (server.listenerCount() > 0) {
                    Thread.sleep(1000);
                    long now = System.currentTimeMillis();
                    if (!micOpen) {
                        if (now - micFailedAt >= RETRY_MS && server.listenerCount() > 0) openMicrophone();
                    } else if (now - lastFrame >= SILENT_MS) {
                        server.paused(muted ? "muted" : "paused");
                    }
                }
            } catch (InterruptedException ignored) {
                // Stopped.
            } finally {
                synchronized (this) { watchdog = null; }
            }
        }, "babymonitor-watchdog");
        t.setDaemon(true);
        watchdog = t;
        t.start();
    }

    private void showIndicator() {
        host.showOverlay(OVERLAY, OverlaySpec.at(OverlaySpec.TOP_RIGHT).inset(12).onTop(true).touchable(false)
            .enter(OverlaySpec.FADE).exit(OverlaySpec.FADE), new OverlayFactory() {
                @Override public View create(Context context, KsTheme theme) {
                    TextView label = new TextView(context);
                    label.setText(texts.get(Texts.BABY_MONITOR));
                    label.setGravity(Gravity.CENTER);
                    label.setBackground(theme.card());
                    // As tall as the room listened to, whose Talk button sets its height, for the two
                    // to stand alike when both show.
                    label.setPadding(theme.px(18), 0, theme.px(18), 0);
                    label.setMinHeight(theme.px(INDICATOR_DP));
                    theme.styleText(label, 20, 500, "onSurface");
                    // Centred in its pill, without the font's extra room above the letters.
                    label.setIncludeFontPadding(false);
                    Drawable pacifier = new Pacifier(theme.color("primary"));
                    besideText(label, pacifier, theme.px(24));
                    label.setCompoundDrawablePadding(theme.px(8));
                    return label;
                }
            });
    }

    @Override
    public void sound(boolean on) {
        host.publishBinarySensor(SOUND, "Sound", "sound", on);
    }

    /** Announces the port over mDNS, for the Intercom Gateway to let listeners far away through. */
    private void announce(int port) {
        try {
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName(name.isEmpty() ? "Intercom Baby Monitor" : name);
            info.setServiceType(SERVICE);
            info.setPort(port);
            info.setAttribute("version", Server.VERSION);
            // Listeners connect with TLS or without, as Encrypt is set here.
            info.setAttribute("tls", encrypt ? "1" : "0");
            // The service name may be cut or made unique; other kiosks list the room by this.
            if (!name.isEmpty()) info.setAttribute("name", name);
            NsdManager.RegistrationListener l = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo i) {}
                @Override public void onRegistrationFailed(NsdServiceInfo i, int error) {
                    host.log("mDNS announcement failed: " + error);
                }
                @Override public void onServiceUnregistered(NsdServiceInfo i) {}
                @Override public void onUnregistrationFailed(NsdServiceInfo i, int error) {}
            };
            nsd().registerService(info, NsdManager.PROTOCOL_DNS_SD, l);
            announced = l;
        } catch (RuntimeException e) {
            host.log("mDNS announcement failed: " + e.getMessage());
        }
    }

    private void unannounce() {
        NsdManager.RegistrationListener l = announced;
        announced = null;
        if (l == null) return;
        try {
            nsd().unregisterService(l);
        } catch (RuntimeException ignored) {
            // Not registered after all.
        }
    }

    private NsdManager nsd() {
        return (NsdManager) host.applicationContext().getSystemService(Context.NSD_SERVICE);
    }

    /**
     * Plays a listener's voice. Stopping lets what arrived play out; the player stays for the next
     * time and goes with the plugin.
     */
    @Override
    public synchronized void talking(boolean on) {
        if (on && speaker == null) {
            int min = AudioTrack.getMinBufferSize(16000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            speaker = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                .setAudioFormat(new AudioFormat.Builder()
                    .setSampleRate(16000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build())
                .setBufferSizeInBytes(Math.max(min, 2560 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
            speaker.setVolume(gain(talkVolume));
        }
        if (on) {
            speaker.play();
        } else if (speaker != null) {
            speaker.stop();
        }
    }

    /** A new talk-back volume applies at once, also to a voice playing now. */
    private synchronized void talkVolumeChanged() {
        if (speaker != null) speaker.setVolume(gain(talkVolume));
    }

    /**
     * The share of the kiosk's volume as a gain, on a squared taper as Kiosk Satellite's own
     * faders: a linear one would put all the audible change into its lowest fifth.
     */
    static float gain(int percent) {
        float f = percent / 100f;
        return f * f;
    }

    @Override
    public void talk(byte[] pcm) {
        AudioTrack s;
        synchronized (this) { s = speaker; }
        if (s != null) s.write(pcm, 0, pcm.length);
    }

    @Override
    public void log(String message) {
        host.log(message);
    }

    // ---------------------------------------------------------------- listening to another room

    /** The room's sound, on the media stream as a listener's voice, at the room volume. */
    @Override
    public void play(byte[] pcm) {
        AudioTrack t;
        synchronized (this) {
            if (roomPlayer == null) {
                int min = AudioTrack.getMinBufferSize(16000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
                roomPlayer = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                    .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(16000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                    // A second for the Wi-Fi's jitter, without a long delay.
                    .setBufferSizeInBytes(Math.max(min, 32000))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
                roomPlayer.setVolume(gain(listenVolume));
                roomPlayer.play();
            }
            t = roomPlayer;
        }
        // Never block the link: what does not fit is dropped.
        t.write(pcm, 0, pcm.length, AudioTrack.WRITE_NON_BLOCKING);
    }

    /** The indicator and the alarm follow the room listened to. */
    @Override
    public void changed() {
        String room = receiver.room();
        if (room.isEmpty() || !receiver.linked()) talkBack(false);
        if (room.isEmpty()) {
            host.hideOverlay(RECEIVING);
            synchronized (this) {
                if (roomPlayer != null) roomPlayer.release();
                roomPlayer = null;
            }
        } else {
            showReceiving(room, receiver.linked(), receiver.gateOpen(), receiver.alarm());
        }
        alarmTone(!receiver.alarm().isEmpty());
    }

    /**
     * In the top right, over everything, below Baby monitor while this kiosk is listened to as well:
     * the room and its state, in the error colour with the
     * alarm, and while the link is up a button to hold for talking back. A touch on the room stops
     * the alarm, or else stops listening.
     */
    private void showReceiving(String room, boolean linked, boolean sound, String alarm) {
        final Texts t = texts;
        final String text = !alarm.isEmpty() ? alarmText(t, room, alarm)
            : t.get(!linked ? Texts.CONNECTING : sound ? Texts.SOUND : Texts.QUIET, room);
        final boolean alarmed = !alarm.isEmpty();
        host.showOverlay(RECEIVING, OverlaySpec.at(OverlaySpec.TOP_RIGHT).inset(12, indicatorShown ? 12 + INDICATOR_DP + 8 : 12, 12, 12).onTop(true).touchable(true)
            .enter(OverlaySpec.FADE).exit(OverlaySpec.FADE), new OverlayFactory() {
                @Override public View create(Context context, KsTheme theme) {
                    android.widget.LinearLayout row = new android.widget.LinearLayout(context);
                    row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    android.graphics.drawable.GradientDrawable back = theme.card();
                    if (alarmed) back.setColor(theme.color("error"));
                    else if (sound) back.setColor(theme.color("primary"));
                    row.setBackground(back);
                    row.setPadding(theme.px(18), theme.px(8), theme.px(8), theme.px(8));
                    row.setMinimumHeight(theme.px(INDICATOR_DP));

                    TextView label = new TextView(context);
                    label.setText(text);
                    label.setGravity(Gravity.CENTER_VERTICAL);
                    label.setMinHeight(theme.px(44));
                    String role = alarmed ? "onError" : sound ? "onPrimary" : "onSurface";
                    theme.styleText(label, 20, 500, role);
                    label.setIncludeFontPadding(false);
                    label.setPadding(0, 0, theme.px(10), 0);
                    Drawable pacifier = alarmed ? theme.icon("mdi:alert", role) : new Pacifier(theme.color(sound ? role : "primary"));
                    besideText(label, pacifier, theme.px(24));
                    label.setCompoundDrawablePadding(theme.px(8));
                    label.setOnClickListener(v -> {
                        if (!receiver.alarm().isEmpty()) receiver.silence();
                        else listenTo("");
                    });
                    row.addView(label);

                    if (linked) {
                        TextView talk = new TextView(context);
                        talk.setText(texts.get(Texts.TALK));
                        theme.stylePill(talk, true);
                        // The room's text size, and a little wider than a pill, to be found in the dark;
                        // the bigger text takes from the padding, so the button keeps its 44 dp.
                        theme.styleText(talk, 20, 500, "onPrimary");
                        talk.setIncludeFontPadding(false);
                        talk.setPadding(theme.px(28), theme.px(8), theme.px(28), theme.px(8));
                        talk.setMinWidth(theme.px(120));
                        talk.setMinimumWidth(theme.px(120));
                        // On the primary colour of a sound, the other way round, or it would vanish.
                        boolean inverse = sound && !alarmed;
                        if (inverse) {
                            android.graphics.drawable.GradientDrawable fill = new android.graphics.drawable.GradientDrawable();
                            fill.setCornerRadius(theme.px(100));
                            fill.setColor(theme.color("onPrimary"));
                            android.graphics.drawable.GradientDrawable mask = new android.graphics.drawable.GradientDrawable();
                            mask.setCornerRadius(theme.px(100));
                            mask.setColor(android.graphics.Color.WHITE);
                            int ink = theme.color("primary");
                            talk.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(
                                android.graphics.Color.argb(31, android.graphics.Color.red(ink), android.graphics.Color.green(ink), android.graphics.Color.blue(ink))), fill, mask));
                            talk.setTextColor(ink);
                        }
                        Drawable mic = theme.icon("mdi:microphone", inverse ? "primary" : "onPrimary");
                        besideText(talk, mic, theme.px(24));
                        talk.setCompoundDrawablePadding(theme.px(6));
                        // Held, not tapped: it shows pressed at once, before the microphone opens.
                        talk.setOnTouchListener((v, e) -> {
                            switch (e.getActionMasked()) {
                                case android.view.MotionEvent.ACTION_DOWN:
                                    v.setPressed(true);
                                    talkBack(true);
                                    return true;
                                case android.view.MotionEvent.ACTION_UP:
                                case android.view.MotionEvent.ACTION_CANCEL:
                                    v.setPressed(false);
                                    talkBack(false);
                                    return true;
                                default:
                                    return true;
                            }
                        });
                        row.addView(talk);
                    }
                    return row;
                }
            });
    }

    /** Talks back into the room listened to, with this kiosk's microphone, while the button is held. */
    private void talkBack(boolean on) {
        if (on == talkingBack) return;
        if (on) {
            Loudness v = new Loudness();
            v.setMaxDb(roomGainDb);
            voice = v;
        }
        talkingBack = on;
        receiver.talk(on);
        microphoneWanted();
    }

    static String alarmText(Texts t, String room, String alarm) {
        switch (alarm) {
            case Receiver.STOPPED: return t.get(Texts.STOPPED, room);
            case Receiver.MUTED: return t.get(Texts.MUTED, room);
            case Receiver.PAUSED: return t.get(Texts.PAUSED, room);
            default: return t.get(Texts.LOST, room);
        }
    }

    /** A tone on the alarm stream every two seconds while the alarm sounds. */
    private synchronized void alarmTone(boolean on) {
        if (on == (alarmTone != null)) return;
        if (!on) {
            alarmTone.interrupt();
            alarmTone = null;
            return;
        }
        Thread t = new Thread(() -> {
            android.media.ToneGenerator tone = null;
            try {
                tone = new android.media.ToneGenerator(android.media.AudioManager.STREAM_ALARM, 100);
                while (!Thread.currentThread().isInterrupted()) {
                    tone.startTone(android.media.ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 1000);
                    Thread.sleep(2000);
                }
            } catch (InterruptedException | RuntimeException ignored) {
                // Stopped, or no tone on this device.
            } finally {
                if (tone != null) tone.release();
            }
        }, "babymonitor-alarm");
        t.setDaemon(true);
        alarmTone = t;
        t.start();
    }

    /**
     * Puts an icon at the start of a text and both in the middle of the view by the text's
     * capitals, not by its line: a line reaches further below the baseline than above the
     * capitals, so text and icon centred by the line sat too low or too high. Call it after the
     * view's own padding is set.
     */
    private static void besideText(TextView text, Drawable icon, int size) {
        int d = capsBelowLine(text);
        if (icon != null) {
            icon.setBounds(0, d, size, size + d);
            text.setCompoundDrawables(icon, null, null, null);
        }
        // The text, and with it the icon, moves by half of what the padding differs.
        text.setPadding(text.getPaddingLeft(), text.getPaddingTop() + Math.max(0, -2 * d),
            text.getPaddingRight(), text.getPaddingBottom() + Math.max(0, 2 * d));
    }

    /** How far the middle of the capitals lies below the middle of the line, in pixels. */
    private static int capsBelowLine(TextView text) {
        android.graphics.Paint.FontMetrics m = text.getPaint().getFontMetrics();
        android.graphics.Rect caps = new android.graphics.Rect();
        text.getPaint().getTextBounds("H", 0, 1, caps);
        float line = text.getIncludeFontPadding() ? (m.top + m.bottom) / 2 : (m.ascent + m.descent) / 2;
        return Math.round(caps.exactCenterY() - line);
    }

}
