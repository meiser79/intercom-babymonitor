// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

public final class VoxGateTest {
    /** One 80 ms frame of a 440 Hz tone at about db dBFS RMS; below -89 dBFS silence. */
    static byte[] frame(double db) {
        byte[] out = new byte[2560];
        if (db < -89) return out;
        double peak = 32768.0 * Math.pow(10, db / 20) * Math.sqrt(2.0);
        for (int i = 0; i < 1280; i++) {
            int v = (int) Math.max(-32768, Math.min(32767, peak * Math.sin(2 * Math.PI * 440 * i / 16000)));
            out[2 * i] = (byte) v;
            out[2 * i + 1] = (byte) (v >> 8);
        }
        return out;
    }

    /** Feeds ms of audio at db; returns whether the gate is open after the last frame. */
    static boolean run(VoxGate g, double db, long ms) {
        boolean open = false;
        for (int i = 0; i < ms / 80; i++) open = g.feed(frame(db));
        return open;
    }

    static void near(double expected, double actual, double delta) {
        assert Math.abs(expected - actual) <= delta : expected + " != " + actual;
    }

    public static void main(String[] args) {
        // The level of a tone is measured.
        near(-30, VoxGate.dbfs(frame(-30)), 0.5);
        near(VoxGate.SILENCE_DB, VoxGate.dbfs(frame(-100)), 0);

        // Stays closed in silence.
        VoxGate g = new VoxGate();
        assert !run(g, -70, 60000);

        // A single click does not open.
        g = new VoxGate();
        run(g, -70, 10000);
        assert !g.feed(frame(-20));
        assert !g.feed(frame(-70));
        assert !run(g, -70, 2000);

        // Opens after 240 ms of sound.
        g = new VoxGate();
        run(g, -70, 10000);
        assert !g.feed(frame(-25));
        assert !g.feed(frame(-25));
        assert g.feed(frame(-25));

        // Holds five seconds after the sound; the smoothed level takes about a second to fall.
        g = new VoxGate();
        run(g, -70, 10000);
        run(g, -25, 1000);
        assert g.isOpen();
        assert run(g, -70, 4000);
        assert !run(g, -70, 4000);

        // A sound during the hold keeps it open.
        g = new VoxGate();
        run(g, -70, 10000);
        run(g, -25, 1000);
        run(g, -70, 3000);
        run(g, -25, 500);
        assert run(g, -70, 4000);
        assert !run(g, -70, 4000);

        // Steady sound raises the floor and the gate closes; a cry still stands out.
        g = new VoxGate();
        run(g, -70, 10000);
        run(g, -55, 70000);
        near(-55, g.floorDb(), 1);
        assert !g.isOpen();
        assert run(g, -30, 1000);

        // A long, loud cry cannot raise the floor out of reach.
        g = new VoxGate();
        run(g, -70, 10000);
        run(g, -20, 120000);
        near(VoxGate.MAX_FLOOR_DB, g.floorDb(), 0);
        assert g.isOpen();

        // The threshold stays in its range.
        g = new VoxGate();
        g.setAboveFloorDb(0);
        near(VoxGate.MIN_ABOVE_FLOOR_DB, g.aboveFloorDb(), 0);
        g.setAboveFloorDb(100);
        near(VoxGate.MAX_ABOVE_FLOOR_DB, g.aboveFloorDb(), 0);
        g.setAboveFloorDb(Double.NaN);
        near(VoxGate.DEFAULT_ABOVE_FLOOR_DB, g.aboveFloorDb(), 0);
        System.out.println("VoxGateTest passed");
    }
}
