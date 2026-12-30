package uk.iuddite.loungecast;

import java.io.ByteArrayOutputStream;

/** Minimal fragmented-MP4 writer: one init segment per track, one fragment per frame. */
final class Fmp4 {
    static final int VIDEO_SCALE = 90000;

    private Fmp4() {}

    // ---- byte helpers ----
    private static final class Out extends ByteArrayOutputStream {
        Out u8(int v) { write(v); return this; }
        Out u16(int v) { write(v >> 8); write(v); return this; }
        Out u32(long v) { u16((int) (v >> 16) & 0xffff); u16((int) v & 0xffff); return this; }
        Out u64(long v) { u32(v >>> 32); u32(v & 0xffffffffL); return this; }
        Out raw(byte[] b) { write(b, 0, b.length); return this; }
        Out zero(int n) { for (int i = 0; i < n; i++) write(0); return this; }
        Out str(String s) { for (int i = 0; i < s.length(); i++) write(s.charAt(i)); return this; }
    }

    private static byte[] box(String type, byte[]... parts) {
        int n = 8;
        for (byte[] p : parts) n += p.length;
        Out o = new Out();
        o.u32(n).str(type);
        for (byte[] p : parts) o.raw(p);
        return o.toByteArray();
    }

    private static byte[] matrix() {
        return new Out().u32(0x10000).zero(12).u32(0x10000).zero(12).u32(0x40000000).toByteArray();
    }

    private static byte[] init(boolean video, int scale, int w, int h, byte[] sampleEntry) {
        byte[] ftyp = box("ftyp", new Out().str("isom").u32(0x200).str("isomiso5avc1mp41").toByteArray());
        byte[] mvhd = box("mvhd", new Out().u32(0).u32(0).u32(0).u32(1000).u32(0)
                .u32(0x10000).u16(0x100).zero(10).raw(matrix()).zero(24).u32(2).toByteArray());
        byte[] tkhd = box("tkhd", new Out().u32(3).u32(0).u32(0).u32(1).u32(0).u32(0).zero(8)
                .u16(0).u16(0).u16(video ? 0 : 0x100).u16(0).raw(matrix())
                .u32((long) w << 16).u32((long) h << 16).toByteArray());
        byte[] mdhd = box("mdhd", new Out().u32(0).u32(0).u32(0).u32(scale).u32(0).u16(0x55c4).u16(0).toByteArray());
        byte[] hdlr = box("hdlr", new Out().u32(0).u32(0).str(video ? "vide" : "soun").zero(12)
                .str(video ? "Video" : "Sound").u8(0).toByteArray());
        byte[] head = video ? box("vmhd", new Out().u32(1).zero(8).toByteArray())
                : box("smhd", new Out().u32(0).zero(4).toByteArray());
        byte[] dinf = box("dinf", box("dref", new Out().u32(0).u32(1).toByteArray(),
                box("url ", new Out().u32(1).toByteArray())));
        byte[] stbl = box("stbl",
                box("stsd", new Out().u32(0).u32(1).toByteArray(), sampleEntry),
                box("stts", new byte[8]), box("stsc", new byte[8]),
                box("stsz", new byte[12]), box("stco", new byte[8]));
        byte[] trak = box("trak", tkhd, box("mdia", mdhd, hdlr, box("minf", head, dinf, stbl)));
        byte[] mvex = box("mvex", box("trex", new Out().u32(0).u32(1).u32(1).zero(12).toByteArray()));
        byte[] moov = box("moov", mvhd, trak, mvex);
        return new Out().raw(ftyp).raw(moov).toByteArray();
    }

    /** sps and pps without start codes. */
    static byte[] videoInit(int w, int h, byte[] sps, byte[] pps) {
        byte[] avcC = box("avcC", new Out().u8(1).u8(sps[1]).u8(sps[2]).u8(sps[3]).u8(0xff)
                .u8(0xe1).u16(sps.length).raw(sps).u8(1).u16(pps.length).raw(pps).toByteArray());
        byte[] entry = box("avc1", new Out().zero(6).u16(1).zero(16).u16(w).u16(h)
                .u32(0x480000).u32(0x480000).u32(0).u16(1).zero(32).u16(0x18).u16(0xffff).toByteArray(), avcC);
        return init(true, VIDEO_SCALE, w, h, entry);
    }

    static String videoCodec(byte[] sps) {
        return String.format(java.util.Locale.ROOT, "avc1.%02X%02X%02X", sps[1] & 255, sps[2] & 255, sps[3] & 255);
    }

    /** asc = AudioSpecificConfig (the encoder's csd-0). */
    static byte[] audioInit(int rate, int channels, byte[] asc) {
        byte[] dec = new Out().u8(4).u8(13 + 2 + asc.length).u8(0x40).u8(0x15).zero(3).u32(192000).u32(160000)
                .u8(5).u8(asc.length).raw(asc).toByteArray();
        byte[] es = new Out().u32(0).u8(3).u8(3 + dec.length + 3).u16(1).u8(0).raw(dec)
                .u8(6).u8(1).u8(2).toByteArray();
        byte[] entry = box("mp4a", new Out().zero(6).u16(1).zero(8).u16(channels).u16(16).zero(4)
                .u32((long) rate << 16).toByteArray(), box("esds", es));
        return init(false, rate, 0, 0, entry);
    }

    /** One-sample fragment. decodeTime and duration are in the track's timescale. */
    static byte[] fragment(int seq, long decodeTime, int duration, boolean key, byte[] sample) {
        final int moofSize = 8 + 16 + 8 + 16 + 20 + 32;
        Out o = new Out();
        o.u32(moofSize).str("moof");
        o.u32(16).str("mfhd").u32(0).u32(seq);
        o.u32(moofSize - 24).str("traf");
        o.u32(16).str("tfhd").u32(0x020000).u32(1);
        o.u32(20).str("tfdt").u32(0x01000000).u64(decodeTime);
        o.u32(32).str("trun").u32(0x000701).u32(1).u32(moofSize + 8)
                .u32(duration).u32(sample.length).u32(key ? 0x02000000 : 0x01010000);
        o.u32(8 + sample.length).str("mdat").raw(sample);
        return o.toByteArray();
    }

    /** Annex-B access unit to length-prefixed NALs, keeping only picture slices. */
    static byte[] toAvcc(byte[] d) {
        Out o = new Out();
        int i = nextStart(d, 0);
        while (i < d.length) {
            int begin = i + 3;
            int next = nextStart(d, begin);
            int end = next;
            while (end > begin && next < d.length && d[end - 1] == 0) end--;
            if (end > begin) {
                int t = d[begin] & 31;
                if (t >= 1 && t <= 5) {
                    o.u32(end - begin);
                    o.write(d, begin, end - begin);
                }
            }
            i = next;
        }
        return o.toByteArray();
    }

    /** First NAL of the given type, without start code; null when absent. */
    static byte[] findNal(byte[] d, int type) {
        int i = nextStart(d, 0);
        while (i < d.length) {
            int begin = i + 3;
            int next = nextStart(d, begin);
            int end = next;
            while (end > begin && d[end - 1] == 0) end--;
            if (end > begin && (d[begin] & 31) == type) return java.util.Arrays.copyOfRange(d, begin, end);
            i = next;
        }
        return null;
    }

    private static int nextStart(byte[] d, int from) {
        for (int i = from; i + 2 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) return i;
        }
        return d.length;
    }
}
