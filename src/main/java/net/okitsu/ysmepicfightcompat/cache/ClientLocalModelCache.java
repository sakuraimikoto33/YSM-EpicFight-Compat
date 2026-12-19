package net.okitsu.ysmepicfightcompat.cache;

import net.okitsu.ysmepicfightcompat.CompatMod;
import net.okitsu.ysmepicfightcompat.assets.LocalModelRepository;
import net.okitsu.ysmepicfightcompat.assets.ModelBundle;
import net.okitsu.ysmepicfightcompat.config.ClientPreferences;
import net.okitsu.ysmepicfightcompat.network.geometry.GeometryTransferCodec;

import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Persistent parsed-model fallback for models installed on the client. */
public final class ClientLocalModelCache {
    private static final String KEY_PREFIX = "client\0";
    private static final int MAX_QUEUED_WRITES = 4;
    private static final Set<String> IN_FLIGHT_KEYS = ConcurrentHashMap.newKeySet();
    private static final ThreadPoolExecutor WRITE_BEHIND = new ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(MAX_QUEUED_WRITES),
            task -> {
                Thread writer = new Thread(task, "ysm-ef-cache-writer");
                writer.setDaemon(true);
                return writer;
            });

    private ClientLocalModelCache() {
    }

    public static void maintain() {
        ModelDiskCache.maintain(CompatCachePaths.client(), ModelDiskCache.mebibytes(
                ClientPreferences.CLIENT_MODEL_DISK_CACHE_MIB.get()));
    }

    public static ModelBundle load(String modelId) {
        long maximumBytes = ModelDiskCache.mebibytes(
                ClientPreferences.CLIENT_MODEL_DISK_CACHE_MIB.get());
        return loadFrom(
                CompatCachePaths.client(),
                LocalModelRepository.defaultRoot(),
                CompatCachePaths.sourceIndex(),
                modelId,
                maximumBytes,
                true);
    }

    static ModelBundle loadFrom(
            Path cacheRoot,
            Path ysmRoot,
            Path digestIndex,
            String modelId,
            long maximumBytes,
            boolean asyncWriteBehind) {
        if (maximumBytes <= 0) {
            ModelDiskCache.maintain(cacheRoot, 0);
            return LocalModelRepository.load(ysmRoot, modelId);
        }
        String cacheKey = KEY_PREFIX + modelId;
        Optional<ModelDiskCache.Entry> cached = ModelDiskCache.read(
                cacheRoot, cacheKey, maximumBytes);
        if (cached.isPresent()) {
            byte[] sourceDigest = LocalModelRepository.contentDigest(
                    ysmRoot, modelId, digestIndex);
            if (sourceDigest == null) {
                ModelDiskCache.remove(cacheRoot, cacheKey);
                ModelDiskCache.maintain(cacheRoot, maximumBytes);
                return LocalModelRepository.load(ysmRoot, modelId);
            }
            if (MessageDigest.isEqual(sourceDigest, cached.get().validationDigest())) {
                try {
                    return GeometryTransferCodec.decode(modelId, cached.get().payload());
                } catch (IOException exception) {
                    ModelDiskCache.remove(cacheRoot, cacheKey);
                }
            } else {
                ModelDiskCache.remove(cacheRoot, cacheKey);
            }
        }

        // Cold cache miss or invalidated entry: decode once while computing sourceDigest in-flight.
        LocalModelRepository.LoadedModel loaded = LocalModelRepository.loadWithDigest(
                ysmRoot, modelId, digestIndex);
        if (loaded == null || loaded.model() == null) {
            ModelDiskCache.remove(cacheRoot, cacheKey);
            ModelDiskCache.maintain(cacheRoot, maximumBytes);
            return null;
        }
        if (loaded.sourceDigest() == null) {
            ModelDiskCache.maintain(cacheRoot, maximumBytes);
            return loaded.model();
        }
        if (asyncWriteBehind) {
            persistAsync(cacheRoot, cacheKey, modelId,
                    loaded.sourceDigest(), loaded.model(), maximumBytes);
        } else {
            persistNow(cacheRoot, cacheKey, modelId,
                    loaded.sourceDigest(), loaded.model(), maximumBytes);
        }
        return loaded.model();
    }

    /** Waits for queued write-behind tasks in deterministic tests. */
    static void awaitPendingWrites() {
        try {
            Future<?> barrier = WRITE_BEHIND.submit(() -> { });
            barrier.get();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | RejectedExecutionException ignored) {
        }
    }

    private static void persistAsync(
            Path cacheRoot,
            String cacheKey,
            String modelId,
            byte[] sourceDigest,
            ModelBundle model,
            long maximumBytes) {
        String inFlightId = cacheRoot.toAbsolutePath().normalize() + "|" + cacheKey;
        if (!IN_FLIGHT_KEYS.add(inFlightId)) {
            return;
        }
        byte[] digestCopy = sourceDigest.clone();
        try {
            WRITE_BEHIND.execute(() -> {
                try {
                    persistNow(cacheRoot, cacheKey, modelId, digestCopy, model, maximumBytes);
                } finally {
                    IN_FLIGHT_KEYS.remove(inFlightId);
                }
            });
        } catch (RejectedExecutionException queueFull) {
            IN_FLIGHT_KEYS.remove(inFlightId);
            persistNow(cacheRoot, cacheKey, modelId, digestCopy, model, maximumBytes);
        }
    }

    private static void persistNow(
            Path cacheRoot,
            String cacheKey,
            String modelId,
            byte[] sourceDigest,
            ModelBundle model,
            long maximumBytes) {
        try {
            byte[] payload = GeometryTransferCodec.encode(model);
            byte[] payloadDigest = ModelDiskCache.sha256(payload);
            ModelDiskCache.write(cacheRoot, cacheKey,
                    new ModelDiskCache.Entry(sourceDigest, payloadDigest, payload), maximumBytes);
        } catch (IOException | RuntimeException exception) {
            CompatMod.LOG.debug(
                    "YSM-EF Compat: local model '{}' was not persisted", modelId, exception);
        }
    }
}
