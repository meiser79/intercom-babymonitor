package me.meiser79.babymonitor;

import java.util.HashMap;
import java.util.Map;

/**
 * The words the plugin shows on the kiosk, in the language chosen in its settings. What the Plugin
 * Manager and Home Assistant show stays English: the manifest has one language, and the entities'
 * names and choices stay the same for automations.
 */
final class Texts {
    /** The setting's choices, each in its own language. */
    static final String ENGLISH = "English";
    static final String GERMAN = "Deutsch";

    static final String LISTEN_TO = "listenTo";
    static final String NO_ROOM = "noRoom";
    static final String CANCEL = "cancel";
    static final String STOP_LISTENING = "stopListening";
    static final String BABY_MONITOR = "babyMonitor";
    static final String TALK = "talk";
    static final String CONNECTING = "connecting";
    static final String SOUND = "sound";
    static final String QUIET = "quiet";
    static final String STOPPED = "stopped";
    static final String MUTED = "muted";
    static final String PAUSED = "paused";
    static final String LOST = "lost";

    private static final Map<String, String[]> WORDS = new HashMap<>();
    static {
        // English, German; {room} is the room's name.
        WORDS.put(LISTEN_TO, new String[] {"Listen to", "Zuhören bei"});
        WORDS.put(NO_ROOM, new String[] {"No other kiosk with the baby monitor is on the network.",
                                         "Kein anderer Kiosk mit dem Babyphone ist im Netzwerk."});
        WORDS.put(CANCEL, new String[] {"Cancel", "Abbrechen"});
        WORDS.put(STOP_LISTENING, new String[] {"Stop listening", "Nicht mehr zuhören"});
        WORDS.put(BABY_MONITOR, new String[] {"Baby monitor", "Babyphone"});
        WORDS.put(TALK, new String[] {"Talk", "Sprechen"});
        WORDS.put(CONNECTING, new String[] {"{room} · Connecting…", "{room} · Verbinde…"});
        WORDS.put(SOUND, new String[] {"{room} · Sound", "{room} · Geräusch"});
        WORDS.put(QUIET, new String[] {"{room} · Quiet", "{room} · Ruhig"});
        WORDS.put(STOPPED, new String[] {"The baby monitor on {room} stopped", "{room}: Babyphone beendet"});
        WORDS.put(MUTED, new String[] {"{room}'s microphone is muted", "{room}: Mikrofon stummgeschaltet"});
        WORDS.put(PAUSED, new String[] {"{room}'s microphone is paused", "{room}: Mikrofon pausiert"});
        WORDS.put(LOST, new String[] {"{room} can no longer be heard", "{room}: nicht mehr zu hören"});
    }

    private final int index;

    private Texts(int index) {
        this.index = index;
    }

    /** The words for the setting's choice; English for anything else. */
    static Texts of(Object language) {
        return new Texts(GERMAN.equals(language) ? 1 : 0);
    }

    String get(String key) {
        return WORDS.get(key)[index];
    }

    String get(String key, String room) {
        return get(key).replace("{room}", room);
    }

    /** Whether both are the same language. */
    boolean same(Texts other) {
        return other != null && other.index == index;
    }
}
