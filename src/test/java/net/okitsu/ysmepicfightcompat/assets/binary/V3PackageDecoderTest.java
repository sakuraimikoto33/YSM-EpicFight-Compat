package net.okitsu.ysmepicfightcompat.assets.binary;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class V3PackageDecoderTest {
    private static final long STREAM_SEED = 0xA62B1A2C43842BC3L;
    private static final long WHITENING_SEED = 0xD017CBBA7B5D3581L;

    @Test
    void rejectsTruncatedAndUnsupportedEnvelopesBeforeDecrypting() {
        assertThrows(IllegalArgumentException.class,
                () -> V3PackageDecoder.open(new byte[12]));
        byte[] unsupported = new byte[80];
        unsupported[0] = 'm';
        unsupported[1] = 0;
        unsupported[2] = 2;
        assertThrows(IllegalArgumentException.class,
                () -> V3PackageDecoder.open(unsupported));
    }

    @Test
    void decryptsUnwhitensAndNormalizesMultiSegmentAndOddPaddingEnvelopesWithoutMutatingInput() {
        // Exercise short/unaligned blocks (<64 bytes), odd padding, and all three XChaCha round counts.
        for (int seed = 1; seed <= 9; seed++) {
            Random random = new Random(0x5EED_0000L + seed);
            byte[] smallPayload = new byte[19 + seed * 7];
            random.nextBytes(smallPayload);
            int padding = (seed * 137) & 0x3FF;
            byte[] envelope = syntheticV3Envelope(smallPayload, padding, random, false);
            byte[] before = envelope.clone();

            byte[] decoded = V3PackageDecoder.open(envelope);
            assertArrayEquals(before, envelope, "open() must never mutate the caller's byte[]");
            assertArrayEquals(smallPayload, decoded, "seed=" + seed);
        }

        // Exercise multi-segment RollingXChaCha (>16 KiB feedback transitions), City64 >64B loops,
        // mixed Raw + RLE Zstandard blocks, and unaligned Twister64 tail bytes.
        Random largeRandom = new Random(0xC0FFEE_2026L);
        byte[] multiSegmentPayload = new byte[45_119];
        largeRandom.nextBytes(multiSegmentPayload);
        Arrays.fill(multiSegmentPayload, 8_192, 12_500, (byte) 0x5A);
        byte[] largeEnvelope = syntheticV3Envelope(multiSegmentPayload, 313, largeRandom, true);
        byte[] largeSnapshot = largeEnvelope.clone();

        byte[] largeDecoded = V3PackageDecoder.open(largeEnvelope);
        assertArrayEquals(largeSnapshot, largeEnvelope);
        assertArrayEquals(multiSegmentPayload, largeDecoded);
    }

    @Test
    void rejectsCorruptPaddingInvalidZstdMagicOutOfBoundsBlocksAndMissingFinalBlock() {
        Random random = new Random(77);
        // 1. Padding exceeds payload.
        byte[] badPaddingPlaintext = new byte[]{10, 0, 1, 2};
        assertThrows(IllegalArgumentException.class,
                () -> V3PackageDecoder.open(encryptRawWhitenedPayload(badPaddingPlaintext, random)));

        // 2. Missing Zstandard magic.
        byte[] badMagicPlaintext = new byte[]{0, 0, 1, 2, 3, 4, 5, 6};
        assertThrows(IllegalArgumentException.class,
                () -> V3PackageDecoder.open(encryptRawWhitenedPayload(badMagicPlaintext, random)));

        // 3. Block exceeds frame bounds.
        ByteArrayOutputStream truncatedBlock = new ByteArrayOutputStream();
        truncatedBlock.write(0);
        truncatedBlock.write(0);
        writeLeInt(truncatedBlock, 0xFD2FB528);
        truncatedBlock.write(0xA4);
        writeLeInt(truncatedBlock, 64);
        writeObfuscatedBlockHeader(truncatedBlock, 1, 3, 64);
        truncatedBlock.write(new byte[8], 0, 8);
        assertThrows(IllegalArgumentException.class,
                () -> V3PackageDecoder.open(encryptRawWhitenedPayload(truncatedBlock.toByteArray(), random)));

        // 4. Frame terminates without last=1 block.
        ByteArrayOutputStream noFinalBlock = new ByteArrayOutputStream();
        noFinalBlock.write(0);
        noFinalBlock.write(0);
        writeLeInt(noFinalBlock, 0xFD2FB528);
        noFinalBlock.write(0xA4);
        writeLeInt(noFinalBlock, 4);
        writeObfuscatedBlockHeader(noFinalBlock, 0, 3, 4);
        noFinalBlock.write(new byte[]{1, 2, 3, 4}, 0, 4);
        assertThrows(IllegalArgumentException.class,
                () -> V3PackageDecoder.open(encryptRawWhitenedPayload(noFinalBlock.toByteArray(), random)));
    }

    /**
     * Builds a synthetic crypto-v3 envelope using the independent reference byte-by-byte cipher
     * and RFC 8878 raw/RLE Zstandard blocks obfuscated with YSM's block header XOR mask.
     */
    public static byte[] syntheticV3Envelope(
            byte[] uncompressedPayload, int paddingBytes, Random random, boolean emitRleRun) {
        int clampedPadding = paddingBytes & 0x3FF;
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(clampedPadding & 0xFF);
        frame.write((clampedPadding >>> 8) & 0xFF);
        byte[] pad = new byte[clampedPadding];
        random.nextBytes(pad);
        frame.writeBytes(pad);

        // Zstandard frame header: magic + single-segment 4-byte FCS (0xA0) | obfuscated bit 2 (0x04).
        writeLeInt(frame, 0xFD2FB528);
        frame.write(0xA4);
        writeLeInt(frame, uncompressedPayload.length);

        if (uncompressedPayload.length == 0) {
            writeObfuscatedBlockHeader(frame, 1, 3, 0);
        } else {
            int cursor = 0;
            while (cursor < uncompressedPayload.length) {
                if (emitRleRun && cursor == 8_192 && uncompressedPayload.length >= 12_500) {
                    int rleLen = 12_500 - 8_192;
                    int last = (cursor + rleLen == uncompressedPayload.length) ? 1 : 0;
                    writeObfuscatedBlockHeader(frame, last, 1, rleLen);
                    frame.write(uncompressedPayload[cursor] & 0xFF);
                    cursor += rleLen;
                } else {
                    int maxChunk = emitRleRun && cursor < 8_192
                            ? Math.min(4_096, 8_192 - cursor)
                            : 4_096;
                    int chunk = Math.min(maxChunk, uncompressedPayload.length - cursor);
                    int last = (cursor + chunk == uncompressedPayload.length) ? 1 : 0;
                    writeObfuscatedBlockHeader(frame, last, 3, chunk);
                    frame.write(uncompressedPayload, cursor, chunk);
                    cursor += chunk;
                }
            }
        }
        return encryptRawWhitenedPayload(frame.toByteArray(), random);
    }

    private static byte[] encryptRawWhitenedPayload(byte[] paddedFrame, Random random) {
        byte[] key = new byte[32];
        byte[] nonce = new byte[24];
        byte[] footer = new byte[8];
        random.nextBytes(key);
        random.nextBytes(nonce);
        random.nextBytes(footer);

        byte[] keyMaterial = new byte[56];
        System.arraycopy(key, 0, keyMaterial, 0, 32);
        System.arraycopy(nonce, 0, keyMaterial, 32, 24);

        // Apply Twister64 whitening byte-by-byte (reference specification).
        byte[] streamPlaintext = new byte[paddedFrame.length];
        RefTwister64 twister = new RefTwister64(RefCity64.hashWithSeed(keyMaterial, WHITENING_SEED));
        int pos = 0;
        while (pos < paddedFrame.length) {
            long word = twister.next();
            for (int b = 0; b < 8 && pos < paddedFrame.length; b++, pos++) {
                streamPlaintext[pos] = (byte) (paddedFrame[pos] ^ (word >>> (b * 8)));
            }
        }

        // Apply RollingXChaCha encryption (feedback hashes decrypted streamPlaintext segments).
        long firstHash = RefCity64.hashWithSeed(keyMaterial, STREAM_SEED);
        int rounds = 10 + 10 * (int) Long.remainderUnsigned(firstHash, 3);
        int segLen = (int) (((firstHash & 0x3FL) | 0x40L) << 6);
        RefRollingXChaCha cipher = new RefRollingXChaCha(key, nonce, rounds);
        byte[] ciphertext = new byte[streamPlaintext.length];
        int offset = 0;
        while (offset < streamPlaintext.length) {
            int count = Math.min(segLen, streamPlaintext.length - offset);
            byte[] plainSeg = Arrays.copyOfRange(streamPlaintext, offset, offset + count);
            byte[] encSeg = cipher.transform(plainSeg);
            System.arraycopy(encSeg, 0, ciphertext, offset, count);
            offset += count;
            if (offset < streamPlaintext.length) {
                long feedback = RefCity64.hashWithSeed(plainSeg, STREAM_SEED);
                segLen = cipher.mixFeedback(feedback);
            }
        }

        ByteArrayOutputStream envelope = new ByteArrayOutputStream();
        envelope.writeBytes("ysm-v3-fixture".getBytes(StandardCharsets.UTF_8));
        envelope.write(0);
        writeLeInt(envelope, 3);
        envelope.writeBytes(ciphertext);
        envelope.writeBytes(key);
        envelope.writeBytes(nonce);
        envelope.writeBytes(footer);
        return envelope.toByteArray();
    }

    private static void writeObfuscatedBlockHeader(
            ByteArrayOutputStream out, int last, int ysmType, int decodedSize) {
        int encoded = decodedSize ^ 0xD4E9;
        out.write(((last & 1) << 7) | ((ysmType & 3) << 5) | ((encoded >>> 16) & 0x1F));
        out.write(encoded & 0xFF);
        out.write((encoded >>> 8) & 0xFF);
    }

    private static void writeLeInt(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 24) & 0xFF);
    }

    private static final class RefRollingXChaCha {
        private static final int[] CONSTANTS = {0x61707865, 0x3320646E, 0x79622D32, 0x6B206574};
        private final int[] state = new int[16];
        private int rounds;

        private RefRollingXChaCha(byte[] keyBytes, byte[] nonceBytes, int rounds) {
            int[] key = words(keyBytes);
            int[] nonce = words(nonceBytes);
            int[] h = new int[16];
            System.arraycopy(CONSTANTS, 0, h, 0, 4);
            System.arraycopy(key, 0, h, 4, 8);
            System.arraycopy(nonce, 0, h, 12, 4);
            permute(h, rounds);
            System.arraycopy(CONSTANTS, 0, state, 0, 4);
            state[4] = h[0];
            state[5] = h[1];
            state[6] = h[2];
            state[7] = h[3];
            state[8] = h[12];
            state[9] = h[13];
            state[10] = h[14];
            state[11] = h[15];
            state[14] = nonce[4];
            state[15] = nonce[5];
            this.rounds = rounds;
        }

        private byte[] transform(byte[] input) {
            byte[] out = new byte[input.length];
            int consumed = 0;
            while (consumed < input.length) {
                int[] working = state.clone();
                permute(working, rounds);
                ByteBuffer ks = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
                for (int i = 0; i < 16; i++) {
                    ks.putInt(working[i] + state[i]);
                }
                byte[] block = ks.array();
                int n = Math.min(64, input.length - consumed);
                for (int i = 0; i < n; i++) {
                    out[consumed + i] = (byte) (input[consumed + i] ^ block[i]);
                }
                consumed += n;
                if (++state[12] == 0) {
                    state[13]++;
                }
            }
            return out;
        }

        private int mixFeedback(long hash) {
            rounds = 10 + 10 * (int) Long.remainderUnsigned(hash, 3);
            int low = (int) hash;
            int high = (int) (hash >>> 32);
            for (int i = 4; i < 16; i++) {
                state[i] ^= (i & 1) == 0 ? low : high;
            }
            return (int) (((hash & 0x3FL) | 0x40L) << 6);
        }

        private static void permute(int[] w, int rounds) {
            for (int r = 0; r < rounds; r += 2) {
                q(w, 0, 4, 8, 12);
                q(w, 1, 5, 9, 13);
                q(w, 2, 6, 10, 14);
                q(w, 3, 7, 11, 15);
                q(w, 0, 5, 10, 15);
                q(w, 1, 6, 11, 12);
                q(w, 2, 7, 8, 13);
                q(w, 3, 4, 9, 14);
            }
        }

        private static void q(int[] w, int a, int b, int c, int d) {
            w[a] += w[b];
            w[d] = Integer.rotateLeft(w[d] ^ w[a], 16);
            w[c] += w[d];
            w[b] = Integer.rotateLeft(w[b] ^ w[c], 12);
            w[a] += w[b];
            w[d] = Integer.rotateLeft(w[d] ^ w[a], 8);
            w[c] += w[d];
            w[b] = Integer.rotateLeft(w[b] ^ w[c], 7);
        }

        private static int[] words(byte[] b) {
            int[] res = new int[b.length / 4];
            ByteBuffer buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < res.length; i++) {
                res[i] = buf.getInt();
            }
            return res;
        }
    }

    private static final class RefTwister64 {
        private final long[] state = new long[312];
        private int cursor = 312;

        private RefTwister64(long seed) {
            state[0] = seed;
            for (int i = 1; i < 312; i++) {
                long prev = state[i - 1];
                state[i] = 6364136223846793005L * (prev ^ (prev >>> 62)) + i;
            }
        }

        private long next() {
            if (cursor == 312) {
                for (int i = 0; i < 312; i++) {
                    long c = (state[i] & 0xFFFFFFFF80000000L) | (state[(i + 1) % 312] & 0x7FFFFFFFL);
                    state[i] = state[(i + 156) % 312] ^ (c >>> 1) ^ ((c & 1L) == 0 ? 0L : 0xB5026F5AA96619E9L);
                }
                cursor = 0;
            }
            long v = state[cursor++];
            v ^= (v >>> 29) & 0x5555555555555555L;
            v ^= (v << 17) & 0x71D67FFFEDA60000L;
            v ^= (v << 37) & 0xFFF7EEE000000000L;
            return v ^ (v >>> 43);
        }
    }

    private static final class RefCity64 {
        private static final long K0 = 0xE4986A230E5AAA17L;
        private static final long K1 = 0x91AF10802CAB25A5L;
        private static final long K2 = 0xAF29CE778879D9C7L;
        private static final long KMUL = 0xDE0F6EE09BDBAB91L;

        private static long hashWithSeed(byte[] in, long seed) {
            return hash16(hash(in) - K2, seed);
        }

        private static long hash(byte[] in) {
            int len = in.length;
            if (len <= 16) {
                if (len >= 8) {
                    long mul = K2 + len * 2L;
                    long a = f64(in, 0) + K2;
                    long b = f64(in, len - 8);
                    return hash16(Long.rotateRight(b, 37) * mul + a, (Long.rotateRight(a, 25) + b) * mul, mul);
                }
                if (len >= 4) {
                    long mul = K2 + len * 2L;
                    return hash16(len + ((f32(in, 0) & 0xFFFFFFFFL) << 3), f32(in, len - 4) & 0xFFFFFFFFL, mul);
                }
                if (len == 0) {
                    return K2;
                }
                int a = in[0] & 0xFF, b = in[len >>> 1] & 0xFF, c = in[len - 1] & 0xFF;
                return mix((a + (b << 8)) * K2 ^ (len + (c << 2)) * K0) * K2;
            }
            if (len <= 32) {
                long mul = K2 + len * 2L;
                long a = f64(in, 0) * K1, b = f64(in, 8), c = f64(in, len - 8) * mul, d = f64(in, len - 16) * K2;
                return hash16(Long.rotateRight(a + b, 43) + Long.rotateRight(c, 30) + d,
                        a + Long.rotateRight(b + K2, 18) + c, mul);
            }
            if (len <= 64) {
                long mul = K2 + len * 2L;
                long a = f64(in, 0) * K2, b = f64(in, 8), c = f64(in, len - 24), d = f64(in, len - 32);
                long e = f64(in, 16) * K2, f = f64(in, 24) * 9, g = f64(in, len - 8), h = f64(in, len - 16) * mul;
                long u = Long.rotateRight(a + g, 43) + (Long.rotateRight(b, 30) + c) * 9;
                long v = ((a + g) ^ d) + f + 1;
                long w = Long.reverseBytes((u + v) * mul) + h;
                long x = Long.rotateRight(e + f, 42) + c;
                long y = (Long.reverseBytes((v + w) * mul) + g) * mul;
                long z = e + f + c;
                a = Long.reverseBytes((x + z) * mul + y) + b;
                b = mix((z + a) * mul + d + h) * mul;
                return b + x;
            }
            long x = f64(in, len - 40);
            long y = f64(in, len - 16) + f64(in, len - 56);
            long z = hash16(f64(in, len - 48) + len, f64(in, len - 24));
            long[] v = weak32(in, len - 64, len, z);
            long[] w = weak32(in, len - 32, y + K1, x);
            x = x * K1 + f64(in, 0);
            int rem = (len - 1) & ~63;
            int off = 0;
            do {
                x = Long.rotateRight(x + y + v[0] + f64(in, off + 8), 37) * K1;
                y = Long.rotateRight(y + v[1] + f64(in, off + 48), 42) * K1;
                x ^= w[1];
                y += v[0] + f64(in, off + 40);
                z = Long.rotateRight(z + w[0], 33) * K1;
                v = weak32(in, off, v[1] * K1, x + w[0]);
                w = weak32(in, off + 32, z + w[1], y + f64(in, off + 16));
                long tmp = x;
                x = z;
                z = tmp;
                off += 64;
                rem -= 64;
            } while (rem != 0);
            return hash16(hash16(v[0], w[0]) + mix(y) * K1 + z, hash16(v[1], w[1]) + x);
        }

        private static long[] weak32(byte[] in, int off, long a, long b) {
            long w = f64(in, off), x = f64(in, off + 8), y = f64(in, off + 16), z = f64(in, off + 24);
            a += w;
            b = Long.rotateRight(b + a + z, 21);
            long pa = a;
            a += x + y;
            b += Long.rotateRight(a, 44);
            return new long[]{a + z, b + pa};
        }

        private static long hash16(long a, long b) {
            long x = (a ^ b) * KMUL;
            x ^= x >>> 47;
            long y = (a ^ x) * KMUL;
            y ^= y >>> 47;
            return y * KMUL;
        }

        private static long hash16(long a, long b, long mul) {
            long x = (a ^ b) * mul;
            x ^= x >>> 47;
            long y = (b ^ x) * mul;
            y ^= y >>> 47;
            return y * mul;
        }

        private static long mix(long v) {
            return v ^ (v >>> 47);
        }

        private static long f64(byte[] b, int o) {
            return ByteBuffer.wrap(b, o, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
        }

        private static int f32(byte[] b, int o) {
            return ByteBuffer.wrap(b, o, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        }
    }
}
