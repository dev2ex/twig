package com.twig.fs.zstd;

import java.nio.charset.StandardCharsets;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.Arrays;

public final class NativeZstdHostTest {
    static { System.loadLibrary("twigzstdtest"); }
    private static native byte[] compress(byte[] input, boolean contentSize);
    private static native byte[] largeWindowFrame();
    private static native byte[] decompress(byte[] input, int expected);

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("native zstd regression");
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] result = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }

    private static void streamTests(byte[] plain, byte[] frame) throws Exception {
        try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(concat(frame, frame)))) {
            check(Arrays.equals(concat(plain, plain), in.readAllBytes()));
            try { in.read(new byte[1], Integer.MAX_VALUE, 1); throw new AssertionError(); }
            catch (IndexOutOfBoundsException expected) { }
        }
        InputStream fragmented = new ByteArrayInputStream(concat(frame, frame)) {
            @Override public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 1));
            }
        };
        try (ZstdInputStream in = new ZstdInputStream(fragmented)) {
            byte[] output = new byte[plain.length * 2];
            for (int i = 0; i < output.length; i++) output[i] = (byte) in.read();
            check(in.read() == -1);
            check(Arrays.equals(concat(plain, plain), output));
        }
        for (int n = 0; n < frame.length; n++) {
            try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(Arrays.copyOf(frame, n)))) {
                in.readAllBytes();
                throw new AssertionError("truncated frame accepted: " + n);
            } catch (IOException expected) { }
        }
        try (ZstdInputStream in = new ZstdInputStream(new ByteArrayInputStream(concat(frame, Arrays.copyOf(frame, 3))))) {
            in.readAllBytes();
            throw new AssertionError("truncated second frame accepted");
        } catch (IOException expected) { }
        Method create = ZstdInputStream.class.getDeclaredMethod("nativeCreate");
        Method free = ZstdInputStream.class.getDeclaredMethod("nativeFree", long.class);
        Method decode = ZstdInputStream.class.getDeclaredMethod("nativeDecompress", long.class,
            byte[].class, int.class, int.class, byte[].class, int.class, int.class);
        create.setAccessible(true); free.setAccessible(true); decode.setAccessible(true);
        long ctx = (long) create.invoke(null);
        try {
            byte[] b = new byte[8];
            check((long) decode.invoke(null, ctx, b, -1, 1, b, 0, 1) == -1);
            check((long) decode.invoke(null, ctx, b, 1, Integer.MAX_VALUE, b, 0, 1) == -1);
            check((long) decode.invoke(null, ctx, b, 0, 1, b, 8, 1) == -1);
            check((long) decode.invoke(null, ctx, null, 0, 0, b, 0, 1) == -1);
        } finally { free.invoke(null, ctx); }
    }

    public static void main(String[] args) throws Exception {
        byte[] json = "{\"time\":\"2026-12-10T00:00:00Z\",\"tree\":\"abcdef\",\"paths\":[\"/home\"]}"
            .getBytes(StandardCharsets.UTF_8);
        byte[] unknown = compress(json, false);
        byte[] known = compress(json, true);
        check(Arrays.equals(json, decompress(unknown, -1)));
        check(Arrays.equals(json, decompress(unknown, json.length)));
        check(Arrays.equals(json, decompress(known, -1)));
        check(Arrays.equals(json, decompress(known, json.length)));
        check(decompress(known, json.length - 1) == null);
        check(decompress(unknown, json.length + 1) == null);
        check(decompress(Arrays.copyOf(unknown, unknown.length - 1), -1) == null);
        check(decompress(new byte[0], -1) == null);
        check(decompress(new byte[]{1, 2, 3}, -1) == null);
        check(decompress(concat(unknown, new byte[]{1}), -1) == null);
        byte[] skippable = new byte[]{0x50, 0x2a, 0x4d, 0x18, 0, 0, 0, 0};
        check(Arrays.equals(json, decompress(concat(unknown, skippable), -1)));
        check(Arrays.equals(concat(json, json), decompress(concat(unknown, known), -1)));
        check(decompress(concat(known, unknown), -1) == null);
        check(Arrays.equals(concat(json, json), decompress(concat(known, unknown), json.length * 2)));
        check(decompress(compress(new byte[0], false), -1).length == 0);
        check(decompress(compress(new byte[0], true), -1).length == 0);
        check(decompress(largeWindowFrame(), 0).length == 0);
        check(decompress(largeWindowFrame(), -1) == null);
        byte[] atLimit = new byte[64 * 1024 * 1024];
        for (int i = 0; i < atLimit.length; i += 65537) atLimit[i] = (byte) i;
        atLimit[atLimit.length - 1] = 42;
        check(Arrays.equals(atLimit, decompress(compress(atLimit, false), -1)));
        byte[] abovePlain = new byte[atLimit.length + 1];
        abovePlain[0] = 1;
        abovePlain[abovePlain.length - 1] = 2;
        check(decompress(compress(abovePlain, false), -1) == null);
        byte[] aboveLimit = compress(abovePlain, true);
        check(Arrays.equals(abovePlain, decompress(aboveLimit, -1)));
        check(decompress(aboveLimit, atLimit.length + 1).length == atLimit.length + 1);
        check(decompress(compress(atLimit, true), -1).length == atLimit.length);
        streamTests(json, known);
        System.out.println("Native zstd host regression passed");
    }
}
