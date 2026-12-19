package net.okitsu.ysmepicfightcompat.assets.binary;

import com.github.luben.zstd.ZstdInputStream;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Opens crypto-v3 YSM package envelopes and returns their uncompressed binary payload. */
public final class V3PackageDecoder {
    private static final int TRAILER_BYTES = 64;
    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 24;
    private static final int KEY_MATERIAL_BYTES = KEY_BYTES + NONCE_BYTES;
    private static final int MAX_OUTPUT = 512 * 1024 * 1024;
    private static final int INITIAL_BUFFER_CAP = 64 * 1024 * 1024;
    private static final long STREAM_SEED = 0xA62B1A2C43842BC3L;
    private static final long WHITENING_SEED = 0xD017CBBA7B5D3581L;

    private static final VarHandle LE_INT =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LE_LONG =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private V3PackageDecoder() {
    }

    public static byte[] open(byte[] file) {
        if (file == null || file.length < TRAILER_BYTES + Integer.BYTES + 2) {
            throw new IllegalArgumentException("YSM package is truncated");
        }
        int terminator = 0;
        while (terminator < file.length && file[terminator] != 0) {
            terminator++;
        }
        int encryptedStart = terminator + 1;
        int trailerStart = file.length - TRAILER_BYTES;
        if (encryptedStart + Integer.BYTES > trailerStart) {
            throw new IllegalArgumentException("YSM package header overlaps its trailer");
        }
        int version = readInt(file, encryptedStart);
        if (version != 3) {
            throw new IllegalArgumentException("Unsupported YSM package crypto version: " + version);
        }
        encryptedStart += Integer.BYTES;

        // Copy the ciphertext slice once and perform rolling XChaCha decryption,
        // Twister64 unwhitening, and Zstandard header normalization completely in-place.
        byte[] payload = Arrays.copyOfRange(file, encryptedStart, trailerStart);
        decryptRollingInPlace(payload, file, trailerStart);
        removeWhiteningInPlace(payload, file, trailerStart);
        if (payload.length < 2) {
            throw new IllegalArgumentException("YSM package payload has no padding descriptor");
        }
        int padding = ((payload[0] & 0xFF) | (payload[1] & 0xFF) << 8) & 0x3FF;
        int compressedStart = 2 + padding;
        if (compressedStart > payload.length) {
            throw new IllegalArgumentException("YSM package padding exceeds its payload");
        }
        int compressedLength = payload.length - compressedStart;
        normalizeFrameInPlace(payload, compressedStart, compressedLength);
        return decompress(payload, compressedStart, compressedLength);
    }

    private static void decryptRollingInPlace(byte[] buffer, byte[] keySource, int keyOffset) {
        long firstHash = City64.hashWithSeed(keySource, keyOffset, KEY_MATERIAL_BYTES, STREAM_SEED);
        RollingXChaCha cipher = new RollingXChaCha(keySource, keyOffset, roundCount(firstHash));
        int offset = 0;
        int segmentLength = segmentLength(firstHash);
        while (offset < buffer.length) {
            int count = Math.min(segmentLength, buffer.length - offset);
            cipher.transformInPlace(buffer, offset, count);
            if (offset + count < buffer.length) {
                long feedback = City64.hashWithSeed(buffer, offset, count, STREAM_SEED);
                segmentLength = cipher.mixFeedback(feedback);
            }
            offset += count;
        }
    }

    private static void removeWhiteningInPlace(byte[] buffer, byte[] keySource, int keyOffset) {
        Twister64 generator = new Twister64(
                City64.hashWithSeed(keySource, keyOffset, KEY_MATERIAL_BYTES, WHITENING_SEED));
        int offset = 0;
        int alignedLimit = buffer.length & ~7;
        while (offset < alignedLimit) {
            long word = generator.next();
            LE_LONG.set(buffer, offset, (long) LE_LONG.get(buffer, offset) ^ word);
            offset += Long.BYTES;
        }
        if (offset < buffer.length) {
            long word = generator.next();
            for (int byteIndex = 0; offset < buffer.length; byteIndex++, offset++) {
                buffer[offset] ^= (byte) (word >>> (byteIndex * 8));
            }
        }
    }

    private static void normalizeFrameInPlace(byte[] buffer, int frameOffset, int frameLength) {
        if (frameLength < 5 || readInt(buffer, frameOffset) != 0xFD2FB528) {
            throw new IllegalArgumentException("YSM package does not contain a Zstandard frame");
        }
        byte descriptor = buffer[frameOffset + 4];
        buffer[frameOffset + 4] = (byte) (descriptor & 0xFB);
        int cursor = frameOffset + 4 + frameHeaderLength(descriptor);
        int frameEnd = frameOffset + frameLength;
        while (cursor + 3 <= frameEnd) {
            int first = buffer[cursor] & 0xFF;
            int encodedHeader = ((first & 0x1F) << 16)
                    | (buffer[cursor + 1] & 0xFF)
                    | (buffer[cursor + 2] & 0xFF) << 8;
            int decodedSize = encodedHeader ^ 0xD4E9;
            int ysmType = first >>> 5 & 3;
            int standardType = switch (ysmType) {
                case 0 -> 2;
                case 1 -> 1;
                case 2 -> 3;
                default -> 0;
            };
            int last = first >>> 7 & 1;
            int standardHeader = last | standardType << 1 | decodedSize << 3;
            buffer[cursor] = (byte) standardHeader;
            buffer[cursor + 1] = (byte) (standardHeader >>> 8);
            buffer[cursor + 2] = (byte) (standardHeader >>> 16);
            int storedBytes = standardType == 1 ? 1 : decodedSize;
            if (storedBytes < 0 || storedBytes > frameEnd - cursor - 3) {
                throw new IllegalArgumentException("YSM Zstandard block exceeds frame bounds");
            }
            cursor += 3 + storedBytes;
            if (last != 0) {
                return;
            }
        }
        throw new IllegalArgumentException("YSM Zstandard frame has no final block");
    }

    private static byte[] decompress(byte[] buffer, int frameOffset, int frameLength) {
        int initialCapacity = Math.min(INITIAL_BUFFER_CAP,
                Math.max(64 * 1024, frameLength <= INITIAL_BUFFER_CAP / 2 ? frameLength * 2 : INITIAL_BUFFER_CAP));
        try (ZstdInputStream input = new ZstdInputStream(
                new ByteArrayInputStream(buffer, frameOffset, frameLength));
             ByteArrayOutputStream output = new ByteArrayOutputStream(initialCapacity)) {
            byte[] chunk = new byte[64 * 1024];
            int total = 0;
            int count;
            while ((count = input.read(chunk)) >= 0) {
                if (count > MAX_OUTPUT - total) {
                    throw new IllegalStateException("Expanded YSM package exceeds " + MAX_OUTPUT + " bytes");
                }
                output.write(chunk, 0, count);
                total += count;
            }
            return output.toByteArray();
        } catch (IOException exception) {
            throw new IllegalStateException("Unable to expand YSM package", exception);
        }
    }

    private static int frameHeaderLength(byte descriptor) {
        boolean singleSegment = (descriptor >>> 5 & 1) != 0;
        int dictionaryBytes = switch (descriptor & 3) {
            case 1 -> 1;
            case 2 -> 2;
            case 3 -> 4;
            default -> 0;
        };
        int sizeBits = descriptor >>> 6 & 3;
        int contentSizeBytes = switch (sizeBits) {
            case 0 -> singleSegment ? 1 : 0;
            case 1 -> 2;
            case 2 -> 4;
            default -> 8;
        };
        return 1 + (singleSegment ? 0 : 1) + dictionaryBytes + contentSizeBytes;
    }

    private static int roundCount(long hash) {
        return 10 + 10 * (int) Long.remainderUnsigned(hash, 3);
    }

    private static int segmentLength(long hash) {
        return (int) (((hash & 0x3FL) | 0x40L) << 6);
    }

    private static int readInt(byte[] source, int offset) {
        return (int) LE_INT.get(source, offset);
    }

    private static final class RollingXChaCha {
        private static final int[] CONSTANTS = {
                0x61707865, 0x3320646E, 0x79622D32, 0x6B206574
        };
        private final int[] state = new int[16];
        private final int[] working = new int[16];
        private final byte[] tailBlock = new byte[64];
        private int rounds;

        private RollingXChaCha(byte[] keySource, int keyOffset, int rounds) {
            int[] hState = new int[16];
            System.arraycopy(CONSTANTS, 0, hState, 0, 4);
            for (int index = 0; index < 8; index++) {
                hState[4 + index] = (int) LE_INT.get(keySource, keyOffset + (index << 2));
            }
            int nonceOffset = keyOffset + KEY_BYTES;
            for (int index = 0; index < 4; index++) {
                hState[12 + index] = (int) LE_INT.get(keySource, nonceOffset + (index << 2));
            }
            permute(hState, rounds);
            System.arraycopy(CONSTANTS, 0, state, 0, 4);
            state[4] = hState[0];
            state[5] = hState[1];
            state[6] = hState[2];
            state[7] = hState[3];
            state[8] = hState[12];
            state[9] = hState[13];
            state[10] = hState[14];
            state[11] = hState[15];
            state[14] = (int) LE_INT.get(keySource, nonceOffset + 16);
            state[15] = (int) LE_INT.get(keySource, nonceOffset + 20);
            this.rounds = rounds;
        }

        private void transformInPlace(byte[] buffer, int offset, int length) {
            int consumed = 0;
            while (consumed < length) {
                System.arraycopy(state, 0, working, 0, state.length);
                permute(working, rounds);
                int remaining = length - consumed;
                int position = offset + consumed;
                if (remaining >= 64) {
                    for (int wordIndex = 0; wordIndex < 16; wordIndex += 2) {
                        long low = (working[wordIndex] + state[wordIndex]) & 0xFFFFFFFFL;
                        long high = (working[wordIndex + 1] + state[wordIndex + 1]) & 0xFFFFFFFFL;
                        int byteOffset = position + (wordIndex << 2);
                        LE_LONG.set(buffer, byteOffset,
                                (long) LE_LONG.get(buffer, byteOffset) ^ (low | (high << 32)));
                    }
                    consumed += 64;
                } else {
                    for (int wordIndex = 0; wordIndex < 16; wordIndex++) {
                        LE_INT.set(tailBlock, wordIndex << 2, working[wordIndex] + state[wordIndex]);
                    }
                    for (int byteIndex = 0; byteIndex < remaining; byteIndex++) {
                        buffer[position + byteIndex] ^= tailBlock[byteIndex];
                    }
                    consumed += remaining;
                }
                if (++state[12] == 0) {
                    state[13]++;
                }
            }
        }

        private int mixFeedback(long hash) {
            rounds = roundCount(hash);
            int low = (int) hash;
            int high = (int) (hash >>> 32);
            for (int index = 4; index < state.length; index++) {
                state[index] ^= (index & 1) == 0 ? low : high;
            }
            return segmentLength(hash);
        }

        private static void permute(int[] words, int rounds) {
            for (int round = 0; round < rounds; round += 2) {
                quarter(words, 0, 4, 8, 12);
                quarter(words, 1, 5, 9, 13);
                quarter(words, 2, 6, 10, 14);
                quarter(words, 3, 7, 11, 15);
                quarter(words, 0, 5, 10, 15);
                quarter(words, 1, 6, 11, 12);
                quarter(words, 2, 7, 8, 13);
                quarter(words, 3, 4, 9, 14);
            }
        }

        private static void quarter(int[] words, int a, int b, int c, int d) {
            words[a] += words[b];
            words[d] = Integer.rotateLeft(words[d] ^ words[a], 16);
            words[c] += words[d];
            words[b] = Integer.rotateLeft(words[b] ^ words[c], 12);
            words[a] += words[b];
            words[d] = Integer.rotateLeft(words[d] ^ words[a], 8);
            words[c] += words[d];
            words[b] = Integer.rotateLeft(words[b] ^ words[c], 7);
        }
    }

    private static final class Twister64 {
        private static final int SIZE = 312;
        private static final int OFFSET = 156;
        private static final long MATRIX = 0xB5026F5AA96619E9L;
        private static final long LOWER = 0x7FFFFFFFL;
        private static final long UPPER = 0xFFFFFFFF80000000L;
        private final long[] state = new long[SIZE];
        private int cursor = SIZE;

        private Twister64(long seed) {
            state[0] = seed;
            for (int i = 1; i < state.length; i++) {
                long previous = state[i - 1];
                state[i] = 6364136223846793005L * (previous ^ previous >>> 62) + i;
            }
        }

        private long next() {
            if (cursor == SIZE) {
                refresh();
            }
            long value = state[cursor++];
            value ^= value >>> 29 & 0x5555555555555555L;
            value ^= value << 17 & 0x71D67FFFEDA60000L;
            value ^= value << 37 & 0xFFF7EEE000000000L;
            return value ^ value >>> 43;
        }

        private void refresh() {
            for (int i = 0; i < SIZE; i++) {
                long combined = state[i] & UPPER | state[(i + 1) % SIZE] & LOWER;
                state[i] = state[(i + OFFSET) % SIZE] ^ combined >>> 1
                        ^ ((combined & 1L) == 0 ? 0 : MATRIX);
            }
            cursor = 0;
        }
    }

    private static final class City64 {
        private static final long K0 = 0xE4986A230E5AAA17L;
        private static final long K1 = 0x91AF10802CAB25A5L;
        private static final long K2 = 0xAF29CE778879D9C7L;
        private static final long KMUL = 0xDE0F6EE09BDBAB91L;

        private City64() {
        }

        private static long hashWithSeed(byte[] input, int base, int length, long seed) {
            return hash16(hash(input, base, length) - K2, seed);
        }

        private static long hash(byte[] input, int base, int length) {
            if (length <= 16) {
                return shortHash(input, base, length);
            }
            if (length <= 32) {
                return mediumHash(input, base, length);
            }
            if (length <= 64) {
                return longTailHash(input, base, length);
            }
            long x = fetch64(input, base + length - 40);
            long y = fetch64(input, base + length - 16) + fetch64(input, base + length - 56);
            long z = hash16(fetch64(input, base + length - 48) + length,
                    fetch64(input, base + length - 24));

            long vFirst;
            long vSecond;
            {
                int vOff = base + length - 64;
                long a = length + fetch64(input, vOff);
                long b = Long.rotateRight(z + a + fetch64(input, vOff + 24), 21);
                long prevA = a;
                a += fetch64(input, vOff + 8) + fetch64(input, vOff + 16);
                b += Long.rotateRight(a, 44);
                vFirst = a + fetch64(input, vOff + 24);
                vSecond = b + prevA;
            }

            long wFirst;
            long wSecond;
            {
                int wOff = base + length - 32;
                long a = y + K1 + fetch64(input, wOff);
                long b = Long.rotateRight(x + a + fetch64(input, wOff + 24), 21);
                long prevA = a;
                a += fetch64(input, wOff + 8) + fetch64(input, wOff + 16);
                b += Long.rotateRight(a, 44);
                wFirst = a + fetch64(input, wOff + 24);
                wSecond = b + prevA;
            }

            x = x * K1 + fetch64(input, base);
            int remaining = (length - 1) & ~63;
            int offset = base;
            do {
                x = Long.rotateRight(x + y + vFirst + fetch64(input, offset + 8), 37) * K1;
                y = Long.rotateRight(y + vSecond + fetch64(input, offset + 48), 42) * K1;
                x ^= wSecond;
                y += vFirst + fetch64(input, offset + 40);
                z = Long.rotateRight(z + wFirst, 33) * K1;

                {
                    long z0 = fetch64(input, offset + 24);
                    long a = vSecond * K1 + fetch64(input, offset);
                    long b = Long.rotateRight(x + wFirst + a + z0, 21);
                    long prevA = a;
                    a += fetch64(input, offset + 8) + fetch64(input, offset + 16);
                    b += Long.rotateRight(a, 44);
                    vFirst = a + z0;
                    vSecond = b + prevA;
                }
                {
                    int wOff = offset + 32;
                    long z0 = fetch64(input, wOff + 24);
                    long a = z + wSecond + fetch64(input, wOff);
                    long b = Long.rotateRight(y + fetch64(input, offset + 16) + a + z0, 21);
                    long prevA = a;
                    a += fetch64(input, wOff + 8) + fetch64(input, wOff + 16);
                    b += Long.rotateRight(a, 44);
                    wFirst = a + z0;
                    wSecond = b + prevA;
                }

                long swap = x;
                x = z;
                z = swap;
                offset += 64;
                remaining -= 64;
            } while (remaining != 0);
            return hash16(hash16(vFirst, wFirst) + mix(y) * K1 + z,
                    hash16(vSecond, wSecond) + x);
        }

        private static long shortHash(byte[] input, int base, int length) {
            if (length >= 8) {
                long multiplier = K2 + length * 2L;
                long first = fetch64(input, base) + K2;
                long last = fetch64(input, base + length - 8);
                return hash16(Long.rotateRight(last, 37) * multiplier + first,
                        (Long.rotateRight(first, 25) + last) * multiplier, multiplier);
            }
            if (length >= 4) {
                long multiplier = K2 + length * 2L;
                long first = fetch32(input, base) & 0xFFFFFFFFL;
                return hash16(length + (first << 3),
                        fetch32(input, base + length - 4) & 0xFFFFFFFFL, multiplier);
            }
            if (length == 0) {
                return K2;
            }
            int a = input[base] & 0xFF;
            int b = input[base + (length >>> 1)] & 0xFF;
            int c = input[base + length - 1] & 0xFF;
            return mix((a + (b << 8)) * K2 ^ (length + (c << 2)) * K0) * K2;
        }

        private static long mediumHash(byte[] input, int base, int length) {
            long multiplier = K2 + length * 2L;
            long a = fetch64(input, base) * K1;
            long b = fetch64(input, base + 8);
            long c = fetch64(input, base + length - 8) * multiplier;
            long d = fetch64(input, base + length - 16) * K2;
            return hash16(Long.rotateRight(a + b, 43) + Long.rotateRight(c, 30) + d,
                    a + Long.rotateRight(b + K2, 18) + c, multiplier);
        }

        private static long longTailHash(byte[] input, int base, int length) {
            long multiplier = K2 + length * 2L;
            long a = fetch64(input, base) * K2;
            long b = fetch64(input, base + 8);
            long c = fetch64(input, base + length - 24);
            long d = fetch64(input, base + length - 32);
            long e = fetch64(input, base + 16) * K2;
            long f = fetch64(input, base + 24) * 9;
            long g = fetch64(input, base + length - 8);
            long h = fetch64(input, base + length - 16) * multiplier;
            long u = Long.rotateRight(a + g, 43) + (Long.rotateRight(b, 30) + c) * 9;
            long v = ((a + g) ^ d) + f + 1;
            long w = Long.reverseBytes((u + v) * multiplier) + h;
            long x = Long.rotateRight(e + f, 42) + c;
            long y = (Long.reverseBytes((v + w) * multiplier) + g) * multiplier;
            long z = e + f + c;
            a = Long.reverseBytes((x + z) * multiplier + y) + b;
            b = mix((z + a) * multiplier + d + h) * multiplier;
            return b + x;
        }

        private static long hash16(long first, long second) {
            long a = (first ^ second) * KMUL;
            a ^= a >>> 47;
            long b = (first ^ a) * KMUL;
            b ^= b >>> 47;
            return b * KMUL;
        }

        private static long hash16(long first, long second, long multiplier) {
            long a = (first ^ second) * multiplier;
            a ^= a >>> 47;
            long b = (second ^ a) * multiplier;
            b ^= b >>> 47;
            return b * multiplier;
        }

        private static long mix(long value) {
            return value ^ value >>> 47;
        }

        private static long fetch64(byte[] input, int offset) {
            return (long) LE_LONG.get(input, offset);
        }

        private static int fetch32(byte[] input, int offset) {
            return (int) LE_INT.get(input, offset);
        }
    }
}
