// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Binary property lists ("bplist00"), as far as the app changes one: launchd's job cache
 * (GuestFiles.statusBar) and iOS's camera profile (CameraProfile). Dictionaries are LinkedHashMaps with String keys, arrays Lists,
 * strings Strings, booleans Booleans; every other value (numbers, data, dates, UIDs) is kept
 * as its own bytes and written back as it was. Sets, and dictionaries with keys other than
 * strings, are refused (IllegalArgumentException).
 */
final class Bplist {
    private Bplist() { }

    /** A value kept as the bytes of its object, its marker first. */
    static final class Raw {
        final byte[] bytes;
        Raw(byte[] bytes) { this.bytes = bytes; }
        @Override public boolean equals(Object o) { return o instanceof Raw && Arrays.equals(bytes, ((Raw) o).bytes); }
        @Override public int hashCode() { return Arrays.hashCode(bytes); }
    }

    /** An integer as a plist keeps it (CameraProfile). */
    static Raw integer(long v) {
        int bytes = v >= 0 && v < 0x100 ? 1 : v >= 0 && v < 0x10000 ? 2 : v >= 0 && v < 0x100000000L ? 4 : 8;
        byte[] b = new byte[1 + bytes];
        b[0] = (byte) (0x10 | Integer.numberOfTrailingZeros(bytes));
        for (int i = 0; i < bytes; i++) b[bytes - i] = (byte) (v >>> (8 * i));
        return new Raw(b);
    }

    /** An integer's value (a real's, cut to a whole number), or `otherwise`. */
    static long longValue(Object o, long otherwise) {
        if (!(o instanceof Raw)) return otherwise;
        byte[] b = ((Raw) o).bytes;
        int type = (b[0] & 0xff) >> 4, n = 1 << (b[0] & 0xf);
        if (b.length != 1 + n) return otherwise;
        if (type == 1) return be(b, 1, n);
        if (type == 2 && n == 8) return (long) Double.longBitsToDouble(be(b, 1, 8));
        if (type == 2 && n == 4) return (long) Float.intBitsToFloat((int) be(b, 1, 4));
        return otherwise;
    }

    // ---- reading ----

    static Object read(byte[] b) {
        if (b.length < 40 || !new String(b, 0, 8, StandardCharsets.US_ASCII).equals("bplist00"))
            throw new IllegalArgumentException("not a binary plist");
        int t = b.length - 32;
        int offSize = b[t + 6] & 0xff, refSize = b[t + 7] & 0xff;
        long count = be(b, t + 8, 8), top = be(b, t + 16, 8), table = be(b, t + 24, 8);
        if (count <= 0 || count > b.length || top >= count || table + count * offSize > t)
            throw new IllegalArgumentException("bad trailer");
        return new Reader(b, offSize, refSize, (int) count, (int) table).object((int) top, 0);
    }

    private static final class Reader {
        final byte[] b;
        final int offSize, refSize, count, table;
        Reader(byte[] b, int offSize, int refSize, int count, int table) {
            this.b = b; this.offSize = offSize; this.refSize = refSize; this.count = count; this.table = table;
        }

        Object object(int ref, int depth) {
            if (ref < 0 || ref >= count || depth > 64) throw new IllegalArgumentException("bad reference");
            int at = (int) be(b, table + ref * offSize, offSize);
            if (at < 8 || at >= b.length - 32) throw new IllegalArgumentException("bad offset");
            int marker = b[at] & 0xff, type = marker >> 4, low = marker & 0xf;
            if (marker == 0x08 || marker == 0x09) return marker == 0x09;
            int[] n = {low, at + 1};  // the count and where the payload starts
            if (type >= 4 && type != 8 && low == 0xf) {
                int m = b[at + 1] & 0xff;
                if (m >> 4 != 1) throw new IllegalArgumentException("bad count");
                n[0] = (int) be(b, at + 2, 1 << (m & 0xf));
                n[1] = at + 2 + (1 << (m & 0xf));
            }
            int len = n[0], p = n[1];
            switch (type) {
                case 0: return raw(at, 1);
                case 1: case 2: return raw(at, 1 + (1 << low));
                case 3: return raw(at, 9);
                case 4: return raw(at, p - at + len);
                case 8: return raw(at, 2 + low);
                case 5: return new String(b, p, len, StandardCharsets.US_ASCII);
                case 6: return new String(b, p, len * 2, StandardCharsets.UTF_16BE);
                case 0xA: {
                    List<Object> list = new ArrayList<>(len);
                    for (int i = 0; i < len; i++) list.add(object(ref(p, i), depth + 1));
                    return list;
                }
                case 0xD: {
                    Map<String, Object> map = new LinkedHashMap<>();
                    for (int i = 0; i < len; i++) {
                        Object k = object(ref(p, i), depth + 1);
                        if (!(k instanceof String)) throw new IllegalArgumentException("a key not a string");
                        map.put((String) k, object(ref(p, len + i), depth + 1));
                    }
                    return map;
                }
                default: throw new IllegalArgumentException("object type " + type);
            }
        }

        int ref(int p, int i) { return (int) be(b, p + i * refSize, refSize); }

        Raw raw(int at, int len) {
            if (at + len > b.length - 32) throw new IllegalArgumentException("bad object");
            return new Raw(Arrays.copyOfRange(b, at, at + len));
        }
    }

    private static long be(byte[] b, int at, int n) {
        if (at < 0 || n < 1 || n > 8 || at + n > b.length) throw new IllegalArgumentException("out of bounds");
        long v = 0;
        for (int i = 0; i < n; i++) v = v << 8 | (b[at + i] & 0xff);
        return v;
    }

    // ---- writing ----

    static byte[] write(Object top) {
        // Every object gets a number (strings, booleans and kept values once each), then
        // they are written in that order.
        List<Object> objects = new ArrayList<>();
        Map<Object, Integer> shared = new HashMap<>();
        Map<Object, Integer> containers = new IdentityHashMap<>();
        number(top, objects, shared, containers);
        int refSize = objects.size() < 0x100 ? 1 : objects.size() < 0x10000 ? 2 : 4;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write("bplist00".getBytes(StandardCharsets.US_ASCII), 0, 8);
        long[] offsets = new long[objects.size()];
        for (int i = 0; i < objects.size(); i++) {
            offsets[i] = out.size();
            Object o = objects.get(i);
            if (o instanceof Boolean) out.write((Boolean) o ? 0x09 : 0x08);
            else if (o instanceof Raw) out.write(((Raw) o).bytes, 0, ((Raw) o).bytes.length);
            else if (o instanceof String) {
                String s = (String) o;
                boolean ascii = true;
                for (int c = 0; c < s.length(); c++) ascii &= s.charAt(c) < 0x80;
                byte[] bytes = s.getBytes(ascii ? StandardCharsets.US_ASCII : StandardCharsets.UTF_16BE);
                marker(out, ascii ? 0x5 : 0x6, ascii ? bytes.length : bytes.length / 2);
                out.write(bytes, 0, bytes.length);
            } else if (o instanceof List) {
                List<?> list = (List<?>) o;
                marker(out, 0xA, list.size());
                for (Object e : list) put(out, index(e, shared, containers), refSize);
            } else {
                Map<?, ?> map = (Map<?, ?>) o;
                marker(out, 0xD, map.size());
                for (Object k : map.keySet()) put(out, index(k, shared, containers), refSize);
                for (Object v : map.values()) put(out, index(v, shared, containers), refSize);
            }
        }
        long table = out.size();
        int offSize = table < 0x100 ? 1 : table < 0x10000 ? 2 : table < 0x100000000L ? 4 : 8;
        for (long o : offsets) put(out, o, offSize);
        byte[] trailer = new byte[32];
        trailer[6] = (byte) offSize;
        trailer[7] = (byte) refSize;
        for (int i = 0; i < 8; i++) {
            trailer[8 + i] = (byte) ((long) objects.size() >>> (56 - 8 * i));
            trailer[24 + i] = (byte) (table >>> (56 - 8 * i));
        }  // the top object is the first: 0
        out.write(trailer, 0, 32);
        return out.toByteArray();
    }

    private static void number(Object o, List<Object> objects, Map<Object, Integer> shared, Map<Object, Integer> containers) {
        boolean container = o instanceof Map || o instanceof List;
        if (!container && !(o instanceof String || o instanceof Boolean || o instanceof Raw))
            throw new IllegalArgumentException("cannot write " + o);
        Map<Object, Integer> seen = container ? containers : shared;
        if (seen.containsKey(o)) return;
        seen.put(o, objects.size());
        objects.add(o);
        if (o instanceof List) for (Object e : (List<?>) o) number(e, objects, shared, containers);
        if (o instanceof Map) {
            for (Object k : ((Map<?, ?>) o).keySet()) number(k, objects, shared, containers);
            for (Object v : ((Map<?, ?>) o).values()) number(v, objects, shared, containers);
        }
    }

    private static int index(Object o, Map<Object, Integer> shared, Map<Object, Integer> containers) {
        return (o instanceof Map || o instanceof List ? containers : shared).get(o);
    }

    private static void marker(ByteArrayOutputStream out, int type, int count) {
        if (count < 15) {
            out.write(type << 4 | count);
            return;
        }
        out.write(type << 4 | 0xf);
        if (count < 0x100) { out.write(0x10); put(out, count, 1); }
        else if (count < 0x10000) { out.write(0x11); put(out, count, 2); }
        else { out.write(0x12); put(out, count, 4); }
    }

    private static void put(ByteArrayOutputStream out, long v, int n) {
        for (int i = n - 1; i >= 0; i--) out.write((int) (v >>> (8 * i)));
    }
}
