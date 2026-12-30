// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

/**
 * ITU-T G.722 at 64 kbit/s: 16 kHz PCM16 split by a QMF into a low and a high band, each coded with
 * sub-band ADPCM. One byte carries two samples, so a listener far away takes 64 instead of
 * 256 kbit/s. A client asks for it with the WebSocket subprotocol {@link #NAME}.
 */
final class G722 {
    /** The WebSocket subprotocol that agrees on it. */
    static final String NAME = "intercom-g722";

    private G722() {}

    private static final int[] Q6 = {0, 35, 72, 110, 150, 190, 233, 276, 323, 370, 422, 473, 530, 587, 650, 714,
        786, 858, 940, 1023, 1121, 1219, 1339, 1458, 1612, 1765, 1980, 2195, 2557, 2919, 0, 0};
    private static final int[] ILN = {0, 63, 62, 31, 30, 29, 28, 27, 26, 25, 24, 23, 22, 21, 20, 19,
        18, 17, 16, 15, 14, 13, 12, 11, 10, 9, 8, 7, 6, 5, 4, 0};
    private static final int[] ILP = {0, 61, 60, 59, 58, 57, 56, 55, 54, 53, 52, 51, 50, 49, 48, 47,
        46, 45, 44, 43, 42, 41, 40, 39, 38, 37, 36, 35, 34, 33, 32, 0};
    private static final int[] WL = {-60, -30, 58, 172, 334, 538, 1198, 3042};
    private static final int[] RL42 = {0, 7, 6, 5, 4, 3, 2, 1, 7, 6, 5, 4, 3, 2, 1, 0};
    private static final int[] ILB = {2048, 2093, 2139, 2186, 2233, 2282, 2332, 2383, 2435, 2489, 2543, 2599, 2656,
        2714, 2774, 2834, 2896, 2960, 3025, 3091, 3158, 3228, 3298, 3371, 3444, 3520, 3597, 3676,
        3756, 3838, 3922, 4008};
    private static final int[] QM4 = {0, -20456, -12896, -8968, -6288, -4240, -2584, -1200,
        20456, 12896, 8968, 6288, 4240, 2584, 1200, 0};
    private static final int[] QM6 = {
        -136, -136, -136, -136, -24808, -21904, -19008, -16704,
        -14984, -13512, -12280, -11192, -10232, -9360, -8576, -7856,
        -7192, -6576, -6000, -5456, -4944, -4464, -4008, -3576,
        -3168, -2776, -2400, -2032, -1688, -1360, -1040, -728,
        24808, 21904, 19008, 16704, 14984, 13512, 12280, 11192,
        10232, 9360, 8576, 7856, 7192, 6576, 6000, 5456,
        4944, 4464, 4008, 3576, 3168, 2776, 2400, 2032,
        1688, 1360, 1040, 728, 432, 136, -432, -136};
    private static final int[] QM2 = {-7408, -1616, 7408, 1616};
    private static final int[] QMF = {3, -11, 12, 32, -210, 951, 3876, -805, 362, -156, 53, -11};
    private static final int[] IHN = {0, 1, 0};
    private static final int[] IHP = {0, 3, 2};
    private static final int[] WH = {0, -214, 798};
    private static final int[] RH2 = {2, 1, 2, 1};

    private static int sat16(int x) {
        return x > 32767 ? 32767 : x < -32768 ? -32768 : x;
    }

    private static int scale(int nb, int shift) {
        int wd1 = (nb >> 6) & 31;
        int wd2 = shift - (nb >> 11);
        return wd2 < 0 ? (ILB[wd1] << -wd2) << 2 : (ILB[wd1] >> wd2) << 2;
    }

    /** The adaptive predictor and quantizer scale of one band. */
    private static final class Band {
        int det;
        int s;
        int sp;
        int sz;
        final int[] r = new int[3];
        final int[] a = new int[3];
        final int[] ap = new int[3];
        final int[] p = new int[3];
        final int[] d = new int[7];
        final int[] b = new int[7];
        final int[] bp = new int[7];
        final int[] sg = new int[7];
        int nb;

        Band(int det) {
            this.det = det;
        }

        /** Block 4: reconstruction and the predictor's adaptation, for the quantized difference. */
        void update(int dq) {
            d[0] = dq;
            r[0] = sat16(s + dq);
            p[0] = sat16(sz + dq);

            for (int i = 0; i < 3; i++) sg[i] = p[i] >> 15;
            int wd1 = sat16(a[1] << 2);
            int wd2 = sg[0] == sg[1] ? -wd1 : wd1;
            if (wd2 > 32767) wd2 = 32767;
            int wd3 = sg[0] == sg[2] ? 128 : -128;
            wd3 += wd2 >> 7;
            wd3 += (a[2] * 32512) >> 15;
            if (wd3 > 12288) wd3 = 12288;
            else if (wd3 < -12288) wd3 = -12288;
            ap[2] = wd3;

            sg[0] = p[0] >> 15;
            sg[1] = p[1] >> 15;
            wd1 = sg[0] == sg[1] ? 192 : -192;
            wd2 = (a[1] * 32640) >> 15;
            ap[1] = sat16(wd1 + wd2);
            wd3 = sat16(15360 - ap[2]);
            if (ap[1] > wd3) ap[1] = wd3;
            else if (ap[1] < -wd3) ap[1] = -wd3;

            wd1 = dq == 0 ? 0 : 128;
            sg[0] = dq >> 15;
            for (int i = 1; i < 7; i++) {
                sg[i] = d[i] >> 15;
                wd2 = sg[i] == sg[0] ? wd1 : -wd1;
                wd3 = (b[i] * 32640) >> 15;
                bp[i] = sat16(wd2 + wd3);
            }

            for (int i = 6; i >= 1; i--) {
                d[i] = d[i - 1];
                b[i] = bp[i];
            }
            for (int i = 2; i >= 1; i--) {
                r[i] = r[i - 1];
                p[i] = p[i - 1];
                a[i] = ap[i];
            }

            wd1 = sat16(r[1] + r[1]);
            wd1 = (a[1] * wd1) >> 15;
            wd2 = sat16(r[2] + r[2]);
            wd2 = (a[2] * wd2) >> 15;
            sp = sat16(wd1 + wd2);

            int z = 0;
            for (int i = 6; i >= 1; i--) {
                wd1 = sat16(d[i] + d[i]);
                z += (b[i] * wd1) >> 15;
            }
            sz = sat16(z);

            s = sat16(sp + sz);
        }

        void scaleLow(int ril) {
            nb = ((nb * 127) >> 7) + WL[RL42[ril]];
            if (nb < 0) nb = 0;
            else if (nb > 18432) nb = 18432;
            det = scale(nb, 8);
        }

        void scaleHigh(int ihigh) {
            nb = ((nb * 127) >> 7) + WH[RH2[ihigh]];
            if (nb < 0) nb = 0;
            else if (nb > 22528) nb = 22528;
            det = scale(nb, 10);
        }
    }

    /** Codes 16 kHz PCM16 little endian; keeps its state across frames, one per socket. */
    static final class Encoder {
        private final int[] x = new int[24];
        private final Band lo = new Band(32);
        private final Band hi = new Band(8);
        private int held;
        private boolean odd;

        /** One byte per two samples; an odd sample is kept for the next frame. */
        byte[] encode(byte[] pcm) {
            int samples = pcm.length / 2;
            byte[] out = new byte[(samples + (odd ? 1 : 0)) / 2];
            int n = 0;
            for (int i = 0; i < samples; i++) {
                int v = (short) ((pcm[2 * i + 1] << 8) | (pcm[2 * i] & 255));
                if (!odd) {
                    held = v;
                    odd = true;
                    continue;
                }
                odd = false;
                out[n++] = pair(held, v);
            }
            return out;
        }

        private byte pair(int s0, int s1) {
            System.arraycopy(x, 2, x, 0, 22);
            x[22] = s0;
            x[23] = s1;
            int sumeven = 0;
            int sumodd = 0;
            for (int i = 0; i < 12; i++) {
                sumodd += x[2 * i] * QMF[i];
                sumeven += x[2 * i + 1] * QMF[11 - i];
            }
            int xlow = (sumeven + sumodd) >> 14;
            int xhigh = (sumeven - sumodd) >> 14;

            int el = sat16(xlow - lo.s);
            int wd = el < 0 ? -(el + 1) : el;
            int i = 1;
            while (i < 30) {
                if (wd < (Q6[i] * lo.det) >> 12) break;
                i++;
            }
            int ilow = el < 0 ? ILN[i] : ILP[i];
            int ril = ilow >> 2;
            int dlow = (lo.det * QM4[ril]) >> 15;
            lo.scaleLow(ril);
            lo.update(dlow);

            int eh = sat16(xhigh - hi.s);
            wd = eh < 0 ? -(eh + 1) : eh;
            int mih = wd >= (564 * hi.det) >> 12 ? 2 : 1;
            int ihigh = eh < 0 ? IHN[mih] : IHP[mih];
            int dhigh = (hi.det * QM2[ihigh]) >> 15;
            hi.scaleHigh(ihigh);
            hi.update(dhigh);

            return (byte) ((ihigh << 6) | ilow);
        }
    }

    /** Turns G.722 back into 16 kHz PCM16 little endian; keeps its state, one per socket. */
    static final class Decoder {
        private final int[] x = new int[24];
        private final Band lo = new Band(32);
        private final Band hi = new Band(8);

        /** Two samples per byte. */
        byte[] decode(byte[] g722) {
            byte[] out = new byte[g722.length * 4];
            int n = 0;
            for (byte c : g722) {
                int code = c & 255;
                int ilow = code & 0x3F;
                int ihigh = (code >> 6) & 3;

                int rlow = lo.s + ((lo.det * QM6[ilow]) >> 15);
                if (rlow > 16383) rlow = 16383;
                else if (rlow < -16384) rlow = -16384;
                int ril = ilow >> 2;
                int dlow = (lo.det * QM4[ril]) >> 15;
                lo.scaleLow(ril);
                lo.update(dlow);

                int dhigh = (hi.det * QM2[ihigh]) >> 15;
                int rhigh = dhigh + hi.s;
                if (rhigh > 16383) rhigh = 16383;
                else if (rhigh < -16384) rhigh = -16384;
                hi.scaleHigh(ihigh);
                hi.update(dhigh);

                System.arraycopy(x, 2, x, 0, 22);
                x[22] = rlow + rhigh;
                x[23] = rlow - rhigh;
                int xout1 = 0;
                int xout2 = 0;
                for (int i = 0; i < 12; i++) {
                    xout2 += x[2 * i] * QMF[i];
                    xout1 += x[2 * i + 1] * QMF[11 - i];
                }
                int v1 = sat16(xout1 >> 11);
                int v2 = sat16(xout2 >> 11);
                out[n++] = (byte) v1;
                out[n++] = (byte) (v1 >> 8);
                out[n++] = (byte) v2;
                out[n++] = (byte) (v2 >> 8);
            }
            return out;
        }
    }
}
