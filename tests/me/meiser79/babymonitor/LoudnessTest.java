// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

public final class LoudnessTest {
    static int peak(byte[] pcm) {
        int p = 0;
        for (int i = 0; i < pcm.length / 2; i++) p = Math.max(p, Math.abs((short) ((pcm[2 * i] & 0xff) | (pcm[2 * i + 1] << 8))));
        return p;
    }

    public static void main(String[] args) {
        // A quiet room is raised by the most, 24 dB.
        Loudness l = new Loudness();
        byte[] quiet = VoxGateTest.frame(-50);
        byte[] out = null;
        for (int i = 0; i < 20; i++) out = l.apply(quiet);
        VoxGateTest.near(16.0 * peak(quiet), peak(out), 2);
        // The frame given is left as it was.
        assert peak(quiet) == peak(VoxGateTest.frame(-50));

        // A loud sound after the quiet is turned down in its own frame and does not clip.
        byte[] loud = VoxGateTest.frame(-12);
        out = l.apply(loud);
        assert peak(out) <= Math.max(Loudness.TARGET + 1, peak(loud)) : peak(out);
        assert peak(out) < 32767 : peak(out);

        // Speech at a usual level reaches the target.
        l = new Loudness();
        byte[] speech = VoxGateTest.frame(-30);
        for (int i = 0; i < 20; i++) out = l.apply(speech);
        VoxGateTest.near(Loudness.TARGET, peak(out), 100);

        // A loud room is never turned down below what it was.
        l = new Loudness();
        byte[] full = VoxGateTest.frame(-4);
        for (int i = 0; i < 5; i++) out = l.apply(full);
        assert peak(out) == peak(full);

        // After the loud sound, the gain comes back slowly, not at once.
        l = new Loudness();
        l.apply(VoxGateTest.frame(-12));
        l.apply(quiet);
        assert l.gain() < 2 : l.gain();
        for (int i = 0; i < 200; i++) l.apply(quiet);
        VoxGateTest.near(Loudness.MAX_GAIN, l.gain(), 0.01);

        // A kiosk that hears its room loud is raised less: at most 6 dB, or not at all.
        l.setMaxDb(6);
        l.apply(quiet);
        VoxGateTest.near(Math.pow(10, 6 / 20.0), l.gain(), 0.01);
        l = new Loudness();
        l.setMaxDb(0);
        out = l.apply(quiet);
        assert peak(out) == peak(quiet) : peak(out);
        System.out.println("LoudnessTest passed");
    }
}
