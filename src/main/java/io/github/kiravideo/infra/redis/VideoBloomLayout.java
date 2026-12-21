package io.github.kiravideo.infra.redis;

import io.netty.buffer.Unpooled;

import org.redisson.misc.Hash;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Compatibility adapter for Redisson 4.8.0's Highway128 / StringCodec Bloom layout.
 * Index derivation follows RedissonBloomFilter (Apache-2.0); upgrades require the SDK comparison test. */
final class VideoBloomLayout {
    static final String VERSION = "redisson-4.8.0-string-v1";

    static long[] positions(String id, long bits, int iterations) {
        var encoded = Unpooled.wrappedBuffer(id.getBytes(StandardCharsets.UTF_8));
        long[] hash;
        try {
            hash = Hash.hash128(encoded);
        } finally {
            encoded.release();
        }
        var positions = new long[iterations];
        long value = hash[0];
        for (int index = 0; index < iterations; index++) {
            positions[index] = (value & Long.MAX_VALUE) % bits;
            value += index % 2 == 0 ? hash[1] : hash[0];
        }
        return positions;
    }

    static int offset(long bits) {
        return Math.toIntExact(Math.ceilDiv(bits, 8));
    }

    static byte[] image(long bits, String marker) {
        byte[] tail = marker.getBytes(StandardCharsets.US_ASCII);
        byte[] image = new byte[Math.addExact(offset(bits), tail.length)];
        System.arraycopy(tail, 0, image, offset(bits), tail.length);
        return image;
    }

    static void add(byte[] image, String id, long bits, int iterations) {
        for (long position : positions(id, bits, iterations)) {
            image[(int) (position >>> 3)] |= (byte) (1 << (7 - (int) (position & 7)));
        }
    }

    static String checksum(byte[] image) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(image));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private VideoBloomLayout() {}
}
