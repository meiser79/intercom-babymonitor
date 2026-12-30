package me.meiser79.babymonitor;

public final class TextsTest {
    public static void main(String[] args) {
        Texts en = Texts.of(Texts.ENGLISH);
        Texts de = Texts.of(Texts.GERMAN);

        // Each word in both languages, the room put in where it goes.
        String[] keys = {Texts.LISTEN_TO, Texts.NO_ROOM, Texts.CANCEL, Texts.STOP_LISTENING, Texts.BABY_MONITOR, Texts.TALK,
                         Texts.CONNECTING, Texts.SOUND, Texts.QUIET, Texts.STOPPED, Texts.MUTED, Texts.PAUSED, Texts.LOST};
        for (String key : keys) {
            assert !en.get(key).isEmpty() && !de.get(key).isEmpty() : key;
            assert en.get(key).contains("{room}") == de.get(key).contains("{room}") : key;
        }
        assert de.get(Texts.TALK).equals("Sprechen");
        assert BabyMonitorPlugin.alarmText(de, "Kids", Receiver.MUTED).equals("Kids: Mikrofon stummgeschaltet");
        assert BabyMonitorPlugin.alarmText(en, "Kids", "").equals("Kids can no longer be heard");

        // A setting missing or unknown shows English.
        assert Texts.of(null).get(Texts.TALK).equals("Talk");
        assert Texts.of("Klingon").same(en) && !de.same(en);
        System.out.println("TextsTest passed");
    }
}
