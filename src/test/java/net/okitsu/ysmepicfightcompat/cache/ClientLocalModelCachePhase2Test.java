package net.okitsu.ysmepicfightcompat.cache;

import net.okitsu.ysmepicfightcompat.assets.LocalModelRepository;
import net.okitsu.ysmepicfightcompat.assets.ModelBundle;
import net.okitsu.ysmepicfightcompat.assets.SourceDigestCache;
import net.okitsu.ysmepicfightcompat.assets.binary.V3PackageDecoderTest;
import net.okitsu.ysmepicfightcompat.network.geometry.GeometryTransferCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ClientLocalModelCachePhase2Test {
    private static final String MODEL_ID = "phase2/hero.ysm";
    private static final String CACHE_KEY = "client\0" + MODEL_ID;
    private static final long MAX_CACHE_BYTES = 8L * 1024 * 1024;

    @Test
    void reusesPreExistingDiskCacheWithoutInvalidationAndPersistsSourceDigestIndex(
            @TempDir Path temp) throws Exception {
        Path ysmRoot = temp.resolve("ysm");
        Path cacheRoot = temp.resolve("compat-cache/client");
        Path digestIndex = temp.resolve("compat-cache/source-digests.v1");

        writePrimaryAnimations(ysmRoot, 2);
        writeV3ModelArchive(ysmRoot, MODEL_ID, 0.85F, 0.95F, "azure", 16);

        // Pre-populate a legacy .cache entry exactly as Phase 0/1 produced on disk.
        SourceDigestCache.clearMemory();
        ModelBundle legacyLoaded = LocalModelRepository.load(ysmRoot, MODEL_ID);
        assertNotNull(legacyLoaded);
        byte[] legacyDigest = LocalModelRepository.contentDigest(ysmRoot, MODEL_ID, null);
        assertNotNull(legacyDigest);
        byte[] legacyPayload = GeometryTransferCodec.encode(legacyLoaded);
        byte[] legacyPayloadDigest = ModelDiskCache.sha256(legacyPayload);
        assertTrue(ModelDiskCache.write(cacheRoot, CACHE_KEY,
                new ModelDiskCache.Entry(legacyDigest, legacyPayloadDigest, legacyPayload),
                MAX_CACHE_BYTES));

        Path cacheFile = cacheRoot.resolve(ModelDiskCache.hashKey(CACHE_KEY) + ".cache");
        byte[] originalCacheFileBytes = Files.readAllBytes(cacheFile);

        // Simulate upgrading to Phase 2: cold memory and no source-digests.v1 file yet.
        SourceDigestCache.clearMemory();
        assertFalse(Files.exists(digestIndex));

        ModelBundle restored = ClientLocalModelCache.loadFrom(
                cacheRoot, ysmRoot, digestIndex, MODEL_ID, MAX_CACHE_BYTES, false);
        assertNotNull(restored);
        assertEquals(0.85F, restored.widthScale(), 0.0001F);
        assertEquals(0.95F, restored.heightScale(), 0.0001F);
        assertEquals("azure", restored.defaultTexture());
        assertTrue(restored.animations().containsKey("walk"));

        // Existing .cache file must remain 100% untouched (no rewrite/re-conversion)
        // and cacheRoot must contain ONLY the .cache entry.
        assertArrayEquals(originalCacheFileBytes, Files.readAllBytes(cacheFile));
        assertTrue(Files.exists(digestIndex));
        try (var listed = Files.list(cacheRoot)) {
            List<Path> entries = listed.toList();
            assertEquals(1, entries.size());
            assertEquals(cacheFile.getFileName(), entries.get(0).getFileName());
        }

        // Simulate a subsequent cold JVM restart with old file mtime (>2s racy window).
        Path archive = ysmRoot.resolve("custom").resolve(MODEL_ID);
        Files.setLastModifiedTime(archive, FileTime.fromMillis(System.currentTimeMillis() - 10_000L));
        SourceDigestCache.clearMemory();

        byte[] restartDigestFirst = LocalModelRepository.contentDigest(ysmRoot, MODEL_ID, digestIndex);
        byte[] restartDigestSecond = LocalModelRepository.contentDigest(ysmRoot, MODEL_ID, digestIndex);
        assertArrayEquals(legacyDigest, restartDigestFirst);
        assertArrayEquals(legacyDigest, restartDigestSecond);

        ModelBundle warmLoaded = ClientLocalModelCache.loadFrom(
                cacheRoot, ysmRoot, digestIndex, MODEL_ID, MAX_CACHE_BYTES, true);
        assertNotNull(warmLoaded);
        assertEquals("azure", warmLoaded.defaultTexture());
        assertArrayEquals(originalCacheFileBytes, Files.readAllBytes(cacheFile));
    }

    @Test
    void singlePassColdMissPersistsAsynchronouslyAndInvalidatesOnSameMillisecondSameSizeEdit(
            @TempDir Path temp) throws Exception {
        Path ysmRoot = temp.resolve("ysm");
        Path cacheRoot = temp.resolve("compat-cache/client");
        Path digestIndex = temp.resolve("compat-cache/source-digests.v1");

        writePrimaryAnimations(ysmRoot, 2);
        Path archive = writeV3ModelArchive(ysmRoot, MODEL_ID, 0.75F, 1.05F, "crimson", 32);
        long firstArchiveSize = Files.size(archive);
        SourceDigestCache.clearMemory();

        // Cold miss: single-pass decode + asynchronous write-behind persistence.
        ModelBundle coldLoaded = ClientLocalModelCache.loadFrom(
                cacheRoot, ysmRoot, digestIndex, MODEL_ID, MAX_CACHE_BYTES, true);
        assertNotNull(coldLoaded);
        assertEquals(0.75F, coldLoaded.widthScale(), 0.0001F);
        assertEquals("crimson", coldLoaded.defaultTexture());
        assertEquals(Set.of("Root"), coldLoaded.geometry().bones().keySet());

        ClientLocalModelCache.awaitPendingWrites();

        byte[] firstDigest = LocalModelRepository.contentDigest(ysmRoot, MODEL_ID, digestIndex);
        ModelDiskCache.Entry persisted = ModelDiskCache.read(
                cacheRoot, CACHE_KEY, MAX_CACHE_BYTES).orElseThrow();
        assertArrayEquals(firstDigest, persisted.validationDigest());

        // Immediately overwrite with modified scale (same texture name length & padding -> exact same file size!).
        writeV3ModelArchive(ysmRoot, MODEL_ID, 1.25F, 1.05F, "emerald", 32);
        assertEquals(firstArchiveSize, Files.size(archive),
                "fixture must exercise same-size modification within the racy timestamp window");

        byte[] secondDigest = LocalModelRepository.contentDigest(ysmRoot, MODEL_ID, digestIndex);
        assertNotNull(secondDigest);
        assertFalse(Arrays.equals(firstDigest, secondDigest),
                "same-size edit must invalidate the cached sourceDigest");

        ModelBundle reloaded = ClientLocalModelCache.loadFrom(
                cacheRoot, ysmRoot, digestIndex, MODEL_ID, MAX_CACHE_BYTES, false);
        assertNotNull(reloaded);
        assertEquals(1.25F, reloaded.widthScale(), 0.0001F);
        assertEquals("emerald", reloaded.defaultTexture());

        ModelDiskCache.Entry updatedEntry = ModelDiskCache.read(
                cacheRoot, CACHE_KEY, MAX_CACHE_BYTES).orElseThrow();
        assertArrayEquals(secondDigest, updatedEntry.validationDigest());
    }

    private static Path writeV3ModelArchive(
            Path ysmRoot, String modelId, float widthScale, float heightScale,
            String textureName, int paddingBytes) throws Exception {
        byte[] binaryPayload = minimalModernV3ModelPayload(widthScale, heightScale, textureName);
        byte[] envelope = V3PackageDecoderTest.syntheticV3Envelope(
                binaryPayload, paddingBytes, new Random(99_123L), false);
        Path archive = ysmRoot.resolve("custom").resolve(modelId);
        Files.createDirectories(archive.getParent());
        Files.write(archive, envelope);
        return archive;
    }

    private static byte[] minimalModernV3ModelPayload(
            float widthScale, float heightScale, String textureName) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeInt(out, 32); // Modern format 32
        writeVarUInt(out, 0); // Sounds
        writeVarUInt(out, 0); // Functions
        writeVarUInt(out, 0); // Languages
        writeVarUInt(out, 0); // Vehicles
        writeVarUInt(out, 0); // Projectiles
        writeVarUInt(out, 1); // Entity marker
        writeVarUInt(out, 0); // Animation files
        writeVarUInt(out, 0); // Controllers
        writeVarUInt(out, 1); // 1 texture
        writeText(out, textureName);
        writeText(out, "textures/" + textureName + ".png");
        writeBlob(out, new byte[]{1, 2, 3, 4});
        writeVarUInt(out, 16); // width
        writeVarUInt(out, 16); // height
        writeVarUInt(out, 0);  // format
        writeVarUInt(out, 0);  // flags
        writeVarUInt(out, 0);  // sub-textures

        writeVarUInt(out, 1); // 1 model
        writeVarUInt(out, 1); // player model type
        writeText(out, "main.json");
        // Geometry with 1 bone ("Root") and 0 cubes
        writeVarUInt(out, 1); // 1 bone
        writeText(out, "");   // parent
        writeVarUInt(out, 0); // 0 cubes
        writeText(out, "Root");
        for (int i = 0; i < 5; i++) {
            writeVarUInt(out, 0); // bone flags
        }
        for (int i = 0; i < 6; i++) {
            writeFloat(out, 0.0F); // pivot + rotation
        }
        writeText(out, "geometry.yes_steve_model");
        for (int i = 0; i < 4; i++) {
            writeFloat(out, 0.0F);
        }
        writeVarUInt(out, 0); // visible bounds offset count
        writeFloat(out, 1.0F);
        writeFloat(out, 2.0F);
        writeVarUInt(out, 0); // legacy info flag
        writeVarUInt(out, 0);
        writeVarUInt(out, 0);
        writeVarUInt(out, 0);

        // Properties
        writeText(out, "");
        writeVarUInt(out, 0); // richMetadata = false
        writeFloat(out, widthScale);
        writeFloat(out, heightScale);
        writeVarUInt(out, 0); // extra animations
        writeVarUInt(out, 0); // animation buttons
        writeVarUInt(out, 0); // animation classifications
        writeText(out, textureName);
        writeText(out, "idle");
        writeVarUInt(out, 0); // free model
        writeVarUInt(out, 0); // render layers first
        writeVarUInt(out, 0); // all cutout
        writeVarUInt(out, 0); // disable preview rotation
        writeVarUInt(out, 0); // GUI lighting
        writeVarUInt(out, 0); // merge multiline expressions
        writeText(out, "");
        writeText(out, "");
        writeVarUInt(out, 0); // avatars
        writeVarUInt(out, 0); // background images
        return out.toByteArray();
    }

    private static void writePrimaryAnimations(Path root, int walkDuration) throws Exception {
        Path primary = Files.createDirectories(root.resolve("builtin/default"));
        Files.writeString(primary.resolve("ysm.json"), """
                {"files":{"player":{"animation":{"main":"main.animation.json"}}}}
                """);
        Files.writeString(primary.resolve("main.animation.json"), """
                {"animations":{"walk":{"animation_length":%d,"bones":{}}}}
                """.formatted(walkDuration));
    }

    private static void writeInt(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static void writeFloat(ByteArrayOutputStream out, float v) {
        writeInt(out, Float.floatToRawIntBits(v));
    }

    private static void writeVarUInt(ByteArrayOutputStream out, int v) {
        int cur = v;
        while ((cur & ~0x7F) != 0) {
            out.write((cur & 0x7F) | 0x80);
            cur >>>= 7;
        }
        out.write(cur);
    }

    private static void writeText(ByteArrayOutputStream out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        writeVarUInt(out, b.length);
        out.writeBytes(b);
    }

    private static void writeBlob(ByteArrayOutputStream out, byte[] b) {
        writeVarUInt(out, b.length);
        out.writeBytes(b);
    }
}
