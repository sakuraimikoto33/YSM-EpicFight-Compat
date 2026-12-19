package net.okitsu.ysmepicfightcompat.assets;

import net.okitsu.ysmepicfightcompat.cache.CompatCachePaths;
import net.okitsu.ysmepicfightcompat.cache.ModelDiskCache;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bounded, racy-git-safe lookup cache mapping raw archive envelope hashes (plus schema and
 * inherited primary-animation digests) to the exact 32-byte decoded {@code sourceDigest}.
 *
 * <p>Avoids repeating full {@code V3PackageDecoder.open} decryption + Zstandard decompression
 * on warm disk-cache hits while keeping 100% compatibility with existing {@code .cache} files.
 */
public final class SourceDigestCache {
    private static final int INDEX_MAGIC = 0x59455349; // "YESI"
    private static final int INDEX_VERSION = 1;
    private static final int MAX_ENTRIES = 1_024;
    private static final long RACY_CLEAN_WINDOW_MILLIS = 2_000L;

    private static final Map<DigestKey, byte[]> DIGEST_BY_ENVELOPE_KEY = new LinkedHashMap<>(128, 0.75F, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<DigestKey, byte[]> eldest) {
            return size() > MAX_ENTRIES;
        }
    };

    private static final Map<Path, StatEntry> ENVELOPE_SHA_BY_STAT = new LinkedHashMap<>(128, 0.75F, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Path, StatEntry> eldest) {
            return size() > MAX_ENTRIES;
        }
    };

    private static Path loadedPersistentIndex;

    record EnvelopeProbe(byte[] envelopeSha256, byte[] loadedEnvelopeBytes) {
    }

    private record StatEntry(
            long size,
            long modifiedMillis,
            int modifiedNanos,
            long creationMillis,
            byte[] envelopeSha256) {
    }

    private static final class DigestKey {
        private final byte[] bytes;
        private final int hash;

        private DigestKey(byte[] bytes) {
            this.bytes = bytes.clone();
            this.hash = Arrays.hashCode(this.bytes);
        }

        @Override
        public boolean equals(Object other) {
            return this == other || (other instanceof DigestKey that && Arrays.equals(bytes, that.bytes));
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    private SourceDigestCache() {
    }

    static EnvelopeProbe probeArchive(Path archive, long maxBytes) throws IOException {
        Path normalized = archive.toAbsolutePath().normalize();
        BasicFileAttributes attrs = Files.readAttributes(
                normalized, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || attrs.isSymbolicLink()) {
            throw new IOException("Archive is not a regular file");
        }
        long size = attrs.size();
        if (size < 0 || size > maxBytes) {
            throw new IOException("Model file exceeds " + maxBytes + " bytes: " + archive.getFileName());
        }
        Instant modified = attrs.lastModifiedTime().toInstant();
        long modifiedMillis = attrs.lastModifiedTime().toMillis();
        int modifiedNanos = modified.getNano();
        long creationMillis = attrs.creationTime().toMillis();
        long now = System.currentTimeMillis();
        boolean racySafe = now - modifiedMillis >= RACY_CLEAN_WINDOW_MILLIS;

        if (racySafe) {
            synchronized (ENVELOPE_SHA_BY_STAT) {
                StatEntry cached = ENVELOPE_SHA_BY_STAT.get(normalized);
                if (cached != null
                        && cached.size() == size
                        && cached.modifiedMillis() == modifiedMillis
                        && cached.modifiedNanos() == modifiedNanos
                        && cached.creationMillis() == creationMillis) {
                    return new EnvelopeProbe(cached.envelopeSha256().clone(), null);
                }
            }
        }

        byte[] bytes = Files.readAllBytes(normalized);
        if (bytes.length > maxBytes) {
            throw new IOException("Model file exceeds " + maxBytes + " bytes: " + archive.getFileName());
        }
        byte[] sha = ModelDiskCache.sha256(bytes);
        if (racySafe && bytes.length == size) {
            synchronized (ENVELOPE_SHA_BY_STAT) {
                ENVELOPE_SHA_BY_STAT.put(normalized, new StatEntry(
                        size, modifiedMillis, modifiedNanos, creationMillis, sha.clone()));
            }
        }
        return new EnvelopeProbe(sha, bytes);
    }

    static byte[] lookup(byte[] lookupKey, Path persistentIndex) {
        if (lookupKey == null || lookupKey.length != ModelDiskCache.DIGEST_BYTES) {
            return null;
        }
        ensurePersistentLoaded(persistentIndex);
        DigestKey key = new DigestKey(lookupKey);
        synchronized (DIGEST_BY_ENVELOPE_KEY) {
            byte[] hit = DIGEST_BY_ENVELOPE_KEY.get(key);
            return hit == null ? null : hit.clone();
        }
    }

    static void record(byte[] lookupKey, byte[] sourceDigest, Path persistentIndex) {
        if (lookupKey == null || lookupKey.length != ModelDiskCache.DIGEST_BYTES
                || sourceDigest == null || sourceDigest.length != ModelDiskCache.DIGEST_BYTES) {
            return;
        }
        ensurePersistentLoaded(persistentIndex);
        DigestKey key = new DigestKey(lookupKey);
        Map<DigestKey, byte[]> snapshotToPersist = null;
        synchronized (DIGEST_BY_ENVELOPE_KEY) {
            byte[] existing = DIGEST_BY_ENVELOPE_KEY.get(key);
            if (existing != null && Arrays.equals(existing, sourceDigest)) {
                return;
            }
            DIGEST_BY_ENVELOPE_KEY.put(key, sourceDigest.clone());
            if (persistentIndex != null) {
                Map<DigestKey, byte[]> copy = new LinkedHashMap<>(DIGEST_BY_ENVELOPE_KEY.size());
                DIGEST_BY_ENVELOPE_KEY.forEach((k, v) -> copy.put(k, v.clone()));
                snapshotToPersist = copy;
            }
        }
        if (snapshotToPersist != null) {
            writePersistentIndex(persistentIndex, snapshotToPersist);
        }
    }

    static Path defaultPersistentIndex() {
        try {
            return CompatCachePaths.sourceIndex();
        } catch (RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    /** Clears in-memory caches so unit tests can simulate cold JVM restarts deterministically. */
    public static void clearMemory() {
        synchronized (DIGEST_BY_ENVELOPE_KEY) {
            DIGEST_BY_ENVELOPE_KEY.clear();
            loadedPersistentIndex = null;
        }
        synchronized (ENVELOPE_SHA_BY_STAT) {
            ENVELOPE_SHA_BY_STAT.clear();
        }
    }

    private static void ensurePersistentLoaded(Path indexFile) {
        if (indexFile == null) {
            return;
        }
        Path normalized = indexFile.toAbsolutePath().normalize();
        synchronized (DIGEST_BY_ENVELOPE_KEY) {
            if (normalized.equals(loadedPersistentIndex)) {
                return;
            }
            loadedPersistentIndex = normalized;
            if (!regularFile(normalized) || hasSymbolicSegment(normalized)) {
                return;
            }
            try (DataInputStream input = new DataInputStream(
                    new BufferedInputStream(Files.newInputStream(normalized)))) {
                if (input.readInt() != INDEX_MAGIC || input.readInt() != INDEX_VERSION) {
                    return;
                }
                int count = input.readInt();
                if (count < 0 || count > MAX_ENTRIES) {
                    return;
                }
                for (int index = 0; index < count; index++) {
                    byte[] k = input.readNBytes(ModelDiskCache.DIGEST_BYTES);
                    byte[] v = input.readNBytes(ModelDiskCache.DIGEST_BYTES);
                    if (k.length != ModelDiskCache.DIGEST_BYTES
                            || v.length != ModelDiskCache.DIGEST_BYTES) {
                        return;
                    }
                    DIGEST_BY_ENVELOPE_KEY.putIfAbsent(new DigestKey(k), v);
                }
            } catch (IOException | RuntimeException ignored) {
            }
        }
    }

    private static synchronized void writePersistentIndex(
            Path indexFile, Map<DigestKey, byte[]> entries) {
        Path normalized = indexFile.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent == null || hasSymbolicSegment(parent)) {
            return;
        }
        Path temporary = null;
        try {
            if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(parent);
            }
            if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(parent)) {
                return;
            }
            temporary = Files.createTempFile(parent, ".source-digests-", ".tmp");
            try (DataOutputStream output = new DataOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(temporary)))) {
                output.writeInt(INDEX_MAGIC);
                output.writeInt(INDEX_VERSION);
                output.writeInt(entries.size());
                for (Map.Entry<DigestKey, byte[]> entry : entries.entrySet()) {
                    output.write(entry.getKey().bytes);
                    output.write(entry.getValue());
                }
            }
            try {
                Files.move(temporary, normalized,
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(temporary, normalized, StandardCopyOption.REPLACE_EXISTING);
            }
            temporary = null;
        } catch (IOException | RuntimeException ignored) {
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static boolean regularFile(Path path) {
        return !Files.isSymbolicLink(path)
                && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean hasSymbolicSegment(Path path) {
        Path current = path.getRoot();
        for (Path part : path) {
            current = current == null ? part : current.resolve(part);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)
                    && Files.isSymbolicLink(current)) {
                return true;
            }
        }
        return false;
    }
}
