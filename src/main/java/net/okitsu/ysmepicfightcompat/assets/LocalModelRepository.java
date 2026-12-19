package net.okitsu.ysmepicfightcompat.assets;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.okitsu.ysmepicfightcompat.animation.AnimationClip;
import net.okitsu.ysmepicfightcompat.animation.AnimationController;
import net.okitsu.ysmepicfightcompat.animation.BedrockAnimationControllerParser;
import net.okitsu.ysmepicfightcompat.animation.BedrockAnimationParser;
import net.okitsu.ysmepicfightcompat.assets.binary.V3BinaryPackageParser;
import net.okitsu.ysmepicfightcompat.assets.binary.V2PackageDecoder;
import net.okitsu.ysmepicfightcompat.assets.binary.V3PackageDecoder;
import net.okitsu.ysmepicfightcompat.cache.ModelDiskCache;
import net.okitsu.ysmepicfightcompat.geometry.BedrockGeometryParser;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/** Reads official YSM model sources while leaving all generated state in YSM's own folders. */
public final class LocalModelRepository {
    private static final byte[] MODEL_BUNDLE_SCHEMA =
            "ysm-ef-model-bundle:pbr-materials:molang-sources:multiline-timelines-v1:first-clip-wins:render-flags-v1:culled-flat-faces-v1:unbounded-animation-duration-v1"
                    .getBytes(StandardCharsets.UTF_8);
    private static final byte[] JSON_GEOMETRY_SCHEMA =
            "box-uv-degenerate-faces-v1".getBytes(StandardCharsets.UTF_8);
    private static final Path DEFAULT_ROOT = Path.of("config", "yes_steve_model");
    private static final List<String> CATALOGS = List.of("builtin", "built", "custom", "auth");
    private static final long MAX_MANIFEST = 4L * 1024 * 1024;
    private static final long MAX_GEOMETRY = 64L * 1024 * 1024;
    private static final long MAX_ANIMATION = 64L * 1024 * 1024;
    private static final long MAX_TEXTURE = 128L * 1024 * 1024;
    private static final long MAX_ARCHIVE = 256L * 1024 * 1024;
    private static final int MAX_LEGACY_FILES = 4_096;

    public record LoadedModel(ModelBundle model, byte[] sourceDigest) {
    }

    private LocalModelRepository() {
    }

    public static Path defaultRoot() {
        return DEFAULT_ROOT;
    }

    public static ModelBundle load(String modelId) {
        return load(DEFAULT_ROOT, modelId);
    }

    public static ModelBundle load(Path ysmRoot, String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return null;
        }
        try {
            Optional<LocatedModel> located = locate(ysmRoot, modelId);
            if (located.isEmpty()) {
                return null;
            }
            LocatedModel source = located.get();
            ModelBundle bundle = switch (source.format()) {
                case ARCHIVE -> readArchive(modelId, source.path());
                case MANIFEST_DIRECTORY -> readDirectory(modelId, source.path());
                case LEGACY_DIRECTORY -> readLegacyDirectory(modelId, source.path());
            };
            OfficialDefaultAnimationLibrary.inherit(ysmRoot, bundle);
            return bundle;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static LoadedModel loadWithDigest(String modelId) {
        return loadWithDigest(DEFAULT_ROOT, modelId, SourceDigestCache.defaultPersistentIndex());
    }

    public static LoadedModel loadWithDigest(Path ysmRoot, String modelId, Path persistentIndex) {
        if (modelId == null || modelId.isBlank()) {
            return null;
        }
        try {
            Optional<LocatedModel> located = locate(ysmRoot, modelId);
            if (located.isEmpty()) {
                return null;
            }
            LocatedModel source = located.get();
            if (source.archive()) {
                byte[] envelope = readBounded(source.path(), MAX_ARCHIVE);
                byte[] lookupKey = archiveLookupKey(
                        ysmRoot, modelId, ModelDiskCache.sha256(envelope));
                byte[] cachedDigest = SourceDigestCache.lookup(lookupKey, persistentIndex);
                ModelBundle bundle;
                byte[] sourceDigest;
                if (V2PackageDecoder.hasMagic(envelope)) {
                    Map<String, byte[]> entries = V2PackageDecoder.open(envelope);
                    sourceDigest = cachedDigest != null
                            ? cachedDigest
                            : v2SourceDigest(ysmRoot, modelId, entries);
                    if (cachedDigest == null) {
                        SourceDigestCache.record(lookupKey, sourceDigest, persistentIndex);
                    }
                    bundle = readLegacyEntries(modelId, entries);
                } else {
                    byte[] decrypted = V3PackageDecoder.open(envelope);
                    sourceDigest = cachedDigest != null
                            ? cachedDigest
                            : v3SourceDigest(ysmRoot, modelId, decrypted);
                    if (cachedDigest == null) {
                        SourceDigestCache.record(lookupKey, sourceDigest, persistentIndex);
                    }
                    bundle = V3BinaryPackageParser.parse(modelId, decrypted);
                }
                if (bundle == null) {
                    return null;
                }
                OfficialDefaultAnimationLibrary.inherit(ysmRoot, bundle);
                return new LoadedModel(bundle, sourceDigest);
            }
            ModelBundle bundle = switch (source.format()) {
                case MANIFEST_DIRECTORY -> readDirectory(modelId, source.path());
                case LEGACY_DIRECTORY -> readLegacyDirectory(modelId, source.path());
                case ARCHIVE -> null;
            };
            if (bundle == null) {
                return null;
            }
            OfficialDefaultAnimationLibrary.inherit(ysmRoot, bundle);
            return new LoadedModel(bundle, contentDigest(ysmRoot, modelId, null));
        } catch (Exception ignored) {
            return null;
        }
    }

    public static boolean exists(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return false;
        }
        try {
            return locate(DEFAULT_ROOT, modelId).isPresent();
        } catch (IOException ignored) {
            return false;
        }
    }

    public static Map<String, Boolean> discover() {
        return discover(DEFAULT_ROOT);
    }

    static Map<String, Boolean> discover(Path ysmRoot) {
        Map<String, Boolean> models = new LinkedHashMap<>();
        for (String catalog : CATALOGS) {
            Path catalogRoot = ysmRoot.resolve(catalog);
            if (!Files.isDirectory(catalogRoot, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            try (Stream<Path> paths = Files.walk(catalogRoot)) {
                paths.filter(path -> !Files.isSymbolicLink(path)).forEach(path -> {
                    String leaf = path.getFileName().toString();
                    if (leaf.equals("ysm.json") && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        String id = slashPath(catalogRoot.relativize(path.getParent()));
                        if (!id.isEmpty()) {
                            models.put(id, false);
                        }
                    } else if (leaf.equals("main.json")
                            && isLegacyDirectory(path.getParent())) {
                        String id = slashPath(catalogRoot.relativize(path.getParent()));
                        if (!id.isEmpty()) {
                            models.put(id, false);
                        }
                    } else if (leaf.endsWith(".ysm")
                            && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        models.put(slashPath(catalogRoot.relativize(path)), true);
                    }
                });
            } catch (IOException ignored) {
            }
        }
        return models;
    }

    public static long metadataStamp(String modelId) {
        try {
            Optional<LocatedModel> source = locate(DEFAULT_ROOT, modelId);
            if (source.isEmpty()) {
                return -1L;
            }
            LocatedModel located = source.get();
            if (located.archive()) {
                return avalanche(Files.size(located.path())
                        ^ Long.rotateLeft(Files.getLastModifiedTime(located.path()).toMillis(), 19)
                        ^ modelId.hashCode());
            }
            List<Path> files = regularFiles(located.path());
            long stamp = 0x6A09E667F3BCC909L;
            for (Path file : files) {
                long entry = slashPath(located.path().relativize(file)).hashCode();
                entry ^= Long.rotateLeft(Files.size(file), 13);
                entry ^= Long.rotateLeft(Files.getLastModifiedTime(file).toMillis(), 37);
                stamp = avalanche(stamp ^ entry);
            }
            return stamp;
        } catch (IOException exception) {
            return -1L;
        }
    }

    public static long contentStamp(String modelId) {
        byte[] digest = contentDigest(modelId);
        return digest == null ? -1L : ByteBuffer.wrap(digest).getLong();
    }

    /** Full source digest used to validate persistent parsed-model caches. */
    public static byte[] contentDigest(String modelId) {
        return contentDigest(DEFAULT_ROOT, modelId, SourceDigestCache.defaultPersistentIndex());
    }

    static byte[] contentDigest(Path ysmRoot, String modelId) {
        return contentDigest(ysmRoot, modelId,
                DEFAULT_ROOT.equals(ysmRoot) ? SourceDigestCache.defaultPersistentIndex() : null);
    }

    public static byte[] contentDigest(Path ysmRoot, String modelId, Path persistentIndex) {
        try {
            Optional<LocatedModel> source = locate(ysmRoot, modelId);
            if (source.isEmpty()) {
                return null;
            }
            LocatedModel located = source.get();
            if (located.archive()) {
                SourceDigestCache.EnvelopeProbe probe =
                        SourceDigestCache.probeArchive(located.path(), MAX_ARCHIVE);
                byte[] lookupKey = archiveLookupKey(ysmRoot, modelId, probe.envelopeSha256());
                byte[] cached = SourceDigestCache.lookup(lookupKey, persistentIndex);
                if (cached != null) {
                    return cached;
                }
                byte[] envelope = probe.loadedEnvelopeBytes() != null
                        ? probe.loadedEnvelopeBytes()
                        : readBounded(located.path(), MAX_ARCHIVE);
                byte[] computed = V2PackageDecoder.hasMagic(envelope)
                        ? v2SourceDigest(ysmRoot, modelId, V2PackageDecoder.open(envelope))
                        : v3SourceDigest(ysmRoot, modelId, V3PackageDecoder.open(envelope));
                SourceDigestCache.record(lookupKey, computed, persistentIndex);
                return computed;
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            // Parsed bundle semantics changed while the unreleased wire/cache version remains 1.
            // Rebuild old payloads that discarded material/script/render flags or
            // ignored package/inherited-animation multiline settings or culled flat faces.
            digest.update(MODEL_BUNDLE_SCHEMA);
            digest.update(modelId.getBytes(StandardCharsets.UTF_8));
            // Rebuild JSON-derived bundles that previously dropped subpixel
            // box faces with degenerate UVs. Binary V3 payloads are unaffected.
            digest.update(JSON_GEOMETRY_SCHEMA);
            for (Path file : regularFiles(located.path())) {
                byte[] bytes = readBounded(file, MAX_TEXTURE);
                digest.update(slashPath(located.path().relativize(file)).getBytes(StandardCharsets.UTF_8));
                digest.update(ByteBuffer.allocate(Long.BYTES).putLong(bytes.length).array());
                digest.update(bytes);
            }
            OfficialDefaultAnimationLibrary.contributeDigest(ysmRoot, digest);
            return digest.digest();
        } catch (IOException | NoSuchAlgorithmException | RuntimeException exception) {
            return null;
        }
    }

    private static byte[] archiveLookupKey(
            Path ysmRoot, String modelId, byte[] envelopeSha256) throws NoSuchAlgorithmException {
        MessageDigest key = MessageDigest.getInstance("SHA-256");
        key.update(MODEL_BUNDLE_SCHEMA);
        key.update((byte) 0);
        key.update(modelId.getBytes(StandardCharsets.UTF_8));
        key.update((byte) 0);
        key.update(envelopeSha256);
        key.update((byte) 0);
        OfficialDefaultAnimationLibrary.contributeDigest(ysmRoot, key);
        return key.digest();
    }

    private static byte[] v2SourceDigest(
            Path ysmRoot, String modelId, Map<String, byte[]> entries)
            throws NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(MODEL_BUNDLE_SCHEMA);
        digest.update(modelId.getBytes(StandardCharsets.UTF_8));
        // V2 contains named assets, not the V3 binary model payload.
        // Fingerprint decoded content so randomized encryption material
        // does not invalidate otherwise identical parsed-model caches.
        digest.update("legacy-ysg-package-v2".getBytes(StandardCharsets.UTF_8));
        digest.update(JSON_GEOMETRY_SCHEMA);
        for (String name : entries.keySet().stream().sorted().toList()) {
            byte[] encodedName = name.getBytes(StandardCharsets.UTF_8);
            byte[] bytes = entries.get(name);
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(encodedName.length).array());
            digest.update(encodedName);
            digest.update(ByteBuffer.allocate(Long.BYTES).putLong(bytes.length).array());
            digest.update(bytes);
        }
        OfficialDefaultAnimationLibrary.contributeDigest(ysmRoot, digest);
        return digest.digest();
    }

    private static byte[] v3SourceDigest(
            Path ysmRoot, String modelId, byte[] decrypted) throws NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(MODEL_BUNDLE_SCHEMA);
        digest.update(modelId.getBytes(StandardCharsets.UTF_8));
        digest.update(ByteBuffer.allocate(Long.BYTES).putLong(decrypted.length).array());
        digest.update(decrypted);
        OfficialDefaultAnimationLibrary.contributeDigest(ysmRoot, digest);
        return digest.digest();
    }

    private static ModelBundle readDirectory(String modelId, Path directory) throws IOException {
        JsonObject manifest = JsonParser.parseString(textBounded(
                directory.resolve("ysm.json"), MAX_MANIFEST)).getAsJsonObject();
        ModelBundle bundle = new ModelBundle(modelId);
        JsonObject properties = object(manifest, "properties");
        if (properties != null) {
            bundle.scales(decimal(properties, "width_scale", 0.7F),
                    decimal(properties, "height_scale", 0.7F));
            bundle.defaultTexture(string(properties, "default_texture", ""));
            bundle.allCutout(flag(properties, "all_cutout"));
            bundle.renderLayersFirst(flag(properties, "render_layers_first"));
            bundle.mergeMultilineExpressions(properties.has("merge_multiline_expr")
                    && properties.get("merge_multiline_expr").getAsBoolean());
        }
        JsonObject files = object(manifest, "files");
        JsonObject player = object(files, "player");
        if (player == null) {
            return null;
        }
        JsonObject models = object(player, "model");
        if (models != null && models.has("main")) {
            Path geometry = confine(directory, models.get("main").getAsString());
            if (Files.isRegularFile(geometry, LinkOption.NOFOLLOW_LINKS)) {
                bundle.geometry(BedrockGeometryParser.parse(
                        textBounded(geometry, MAX_GEOMETRY), bundle.allCutout()));
            }
        }
        JsonObject animations = object(player, "animation");
        if (animations != null) {
            for (JsonElement location : animations.asMap().values()) {
                Path file = confine(directory, location.getAsString());
                if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    readAnimationFile(file, bundle.animations(), bundle.mergeMultilineExpressions());
                }
            }
        }
        readControllerDeclarations(directory, player.get("animation_controllers"), bundle);
        readTextures(directory, player.get("texture"), bundle);
        readFunctions(directory, string(files, "function_path", "functions"), bundle);
        return bundle.geometry() == null ? null : bundle;
    }

    private static void readFunctions(Path directory, String relative, ModelBundle bundle)
            throws IOException {
        Path functionRoot = confine(directory, relative);
        rejectLinkedAncestors(functionRoot);
        if (!Files.exists(functionRoot, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isDirectory(functionRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Molang function path is not a directory");
        }
        List<Path> functionFiles = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(functionRoot, 16)) {
            var iterator = paths.iterator();
            int entries = 0;
            while (iterator.hasNext()) {
                Path file = iterator.next();
                if (++entries > ModelFunctionAssets.MAX_FUNCTIONS * 2) {
                    throw new IOException("Too many Molang directory entries");
                }
                BasicFileAttributes attributes = Files.readAttributes(
                        file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink() || attributes.isOther()) {
                    throw new IOException("Linked Molang paths are not accepted");
                }
                if (attributes.isRegularFile() && file.getFileName().toString()
                        .toLowerCase(java.util.Locale.ROOT).endsWith(".molang")) {
                    functionFiles.add(file);
                    if (functionFiles.size() > ModelFunctionAssets.MAX_FUNCTIONS) {
                        throw new IOException("Too many Molang functions");
                    }
                }
            }
        }
        functionFiles.sort(Comparator.comparing(path -> slashPath(functionRoot.relativize(path))));
        long totalBytes = 0;
        for (Path file : functionFiles) {
            rejectLinkedAncestors(file);
            byte[] bytes;
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(ModelFunctionAssets.MAX_SOURCE_BYTES + 1);
            }
            totalBytes += bytes.length;
            if (totalBytes > ModelFunctionAssets.MAX_TOTAL_SOURCE_BYTES) {
                throw new IOException("Molang sources exceed their total size limit");
            }
            String name = ModelFunctionAssets.canonicalName(file.getFileName().toString());
            String source = ModelFunctionAssets.decodeSource(bytes);
            if (bundle.functions().putIfAbsent(name, source) != null) {
                throw new IOException("Duplicate Molang function name");
            }
        }
    }

    private static void rejectLinkedAncestors(Path path) throws IOException {
        for (Path current = path.toAbsolutePath().normalize(); current != null;
             current = current.getParent()) {
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            BasicFileAttributes attributes = Files.readAttributes(
                    current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || attributes.isOther()) {
                throw new IOException("Linked Molang paths are not accepted");
            }
        }
    }

    private static ModelBundle readArchive(String modelId, Path archive) throws IOException {
        byte[] envelope = readBounded(archive, MAX_ARCHIVE);
        if (V2PackageDecoder.hasMagic(envelope)) {
            return readLegacyEntries(modelId, V2PackageDecoder.open(envelope));
        }
        return V3BinaryPackageParser.parse(modelId, V3PackageDecoder.open(envelope));
    }

    private static ModelBundle readLegacyEntries(
            String modelId, Map<String, byte[]> entries) throws IOException {
        return readLegacyModel(modelId, entries.keySet().stream().sorted().toList(),
                (name, limit) -> {
                    byte[] bytes = entries.get(name);
                    if (bytes == null || bytes.length > limit) {
                        throw new IOException("Missing or oversized legacy model asset: " + name);
                    }
                    return bytes;
                });
    }

    private static ModelBundle readLegacyDirectory(String modelId, Path directory)
            throws IOException {
        List<String> names = directRegularFiles(directory).stream()
                .map(file -> file.getFileName().toString()).toList();
        return readLegacyModel(modelId, names,
                (name, limit) -> readBounded(confine(directory, name), limit));
    }

    /** Shares the flat-folder semantics without extracting package assets to disk. */
    private static ModelBundle readLegacyModel(String modelId, List<String> names,
                                               LegacyAssetReader reader) throws IOException {
        String geometryJson = new String(reader.read("main.json", MAX_GEOMETRY),
                StandardCharsets.UTF_8);
        ModelBundle bundle = new ModelBundle(modelId);
        bundle.geometry(BedrockGeometryParser.parse(geometryJson));
        readLegacyScales(geometryJson, bundle);

        for (String name : names) {
            if (name.endsWith(".animation.json")) {
                try {
                    readAnimationSource(new String(reader.read(name, MAX_ANIMATION),
                            StandardCharsets.UTF_8), bundle.animations(), false);
                } catch (Exception ignored) {
                    // Match folder loading: an invalid optional animation file does
                    // not hide otherwise usable geometry and textures.
                }
            } else if (isLegacyPlayerTextureName(name)) {
                bundle.textures().put(stem(name), reader.read(name, MAX_TEXTURE));
            }
        }
        if (!bundle.textures().isEmpty()) {
            bundle.defaultTexture(bundle.textures().keySet().iterator().next());
        }
        return bundle;
    }

    @FunctionalInterface
    private interface LegacyAssetReader {
        byte[] read(String name, long limit) throws IOException;
    }

    private static void readLegacyScales(String geometryJson, ModelBundle bundle) {
        JsonObject root = JsonParser.parseString(geometryJson).getAsJsonObject();
        JsonElement geometries = root.get("minecraft:geometry");
        if (geometries == null || !geometries.isJsonArray()
                || geometries.getAsJsonArray().isEmpty()
                || !geometries.getAsJsonArray().get(0).isJsonObject()) {
            return;
        }
        JsonObject description = object(
                geometries.getAsJsonArray().get(0).getAsJsonObject(), "description");
        if (description != null) {
            bundle.scales(decimal(description, "ysm_width_scale", bundle.widthScale()),
                    decimal(description, "ysm_height_scale", bundle.heightScale()));
        }
    }

    private static void readAnimationFile(Path file, Map<String, AnimationClip> target,
                                          boolean mergeMultiline) {
        try {
            readAnimationSource(textBounded(file, MAX_ANIMATION), target, mergeMultiline);
        } catch (Exception ignored) {
        }
    }

    private static void readAnimationSource(String source, Map<String, AnimationClip> target,
                                            boolean mergeMultiline) {
        JsonObject root = JsonParser.parseString(source).getAsJsonObject();
        JsonObject animations = object(root, "animations");
        if (animations == null) {
            return;
        }
        for (Map.Entry<String, JsonElement> entry : animations.entrySet()) {
            if (entry.getValue().isJsonObject()) {
                // A model can reuse an animation name in a later, specialized file
                // (for example fp_arm). The manifest order is the precedence order:
                // keep the main definition instead of replacing it with a partial one.
                AnimationClip clip = BedrockAnimationParser.parse(
                        entry.getKey(), entry.getValue().getAsJsonObject());
                if (mergeMultiline) {
                    clip.mergeTimelineExpressions();
                }
                target.putIfAbsent(entry.getKey(), clip);
            }
        }
    }

    private static void readControllerDeclarations(Path directory, JsonElement declaration,
                                                   ModelBundle target) throws IOException {
        if (declaration == null || declaration.isJsonNull()) {
            return;
        }
        Iterable<JsonElement> entries = declaration.isJsonArray()
                ? declaration.getAsJsonArray() : List.of(declaration);
        for (JsonElement entry : entries) {
            if (!entry.isJsonPrimitive()) {
                continue;
            }
            Path file = confine(directory, entry.getAsString());
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                readControllerFile(file, target.animationControllers());
            }
        }
    }

    private static void readControllerFile(Path file,
                                           Map<String, AnimationController> target) {
        try {
            JsonObject root = JsonParser.parseString(
                    textBounded(file, MAX_ANIMATION)).getAsJsonObject();
            BedrockAnimationControllerParser.parse(root).forEach(target::putIfAbsent);
        } catch (Exception ignored) {
        }
    }

    private static void readTextures(Path directory, JsonElement declaration,
                                     ModelBundle target) throws IOException {
        if (declaration == null || declaration.isJsonNull()) {
            return;
        }
        Iterable<JsonElement> entries = declaration.isJsonArray()
                ? declaration.getAsJsonArray() : List.of(declaration);
        for (JsonElement entry : entries) {
            String relative = null;
            JsonObject textureObject = null;
            if (entry.isJsonPrimitive()) {
                relative = entry.getAsString();
            } else if (entry.isJsonObject() && entry.getAsJsonObject().has("uv")) {
                textureObject = entry.getAsJsonObject();
                relative = textureObject.get("uv").getAsString();
            }
            if (relative == null) {
                continue;
            }
            Path file = confine(directory, relative);
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                String name = stem(relative);
                // A later declaration with the same selectable name replaces the
                // complete material, not only its base image.
                target.pbrTextures().remove(name);
                target.textures().put(name, readBounded(file, MAX_TEXTURE));
                if (textureObject != null) {
                    ModelBundle.PbrTextures pbr = new ModelBundle.PbrTextures(
                            readPbrTexture(directory, textureObject, "normal"),
                            readPbrTexture(directory, textureObject, "specular"));
                    if (!pbr.isEmpty()) {
                        target.pbrTextures().put(name, pbr);
                    }
                }
            }
        }
    }

    private static ModelBundle.EncodedTexture readPbrTexture(
            Path directory, JsonObject declaration, String channel) throws IOException {
        JsonElement location = declaration.get(channel);
        if (location == null || !location.isJsonPrimitive()) {
            return null;
        }
        Path file = confine(directory, location.getAsString());
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return new ModelBundle.EncodedTexture(readBounded(file, MAX_TEXTURE), null);
    }

    private static Optional<LocatedModel> locate(Path root, String modelId) throws IOException {
        boolean archive = modelId.endsWith(".ysm");
        for (String catalog : CATALOGS) {
            Path candidate = confine(root.resolve(catalog), modelId);
            if (archive && regularFile(candidate)) {
                return Optional.of(new LocatedModel(candidate, ModelFormat.ARCHIVE));
            }
            if (!archive && regularFile(candidate.resolve("ysm.json"))) {
                return Optional.of(new LocatedModel(candidate, ModelFormat.MANIFEST_DIRECTORY));
            }
            if (!archive && isLegacyDirectory(candidate)) {
                return Optional.of(new LocatedModel(candidate, ModelFormat.LEGACY_DIRECTORY));
            }
        }
        return Optional.empty();
    }

    private static boolean isLegacyDirectory(Path directory) {
        if (regularFile(directory.resolve("ysm.json"))
                || !regularFile(directory.resolve("main.json"))
                || !regularFile(directory.resolve("arm.json"))) {
            return false;
        }
        try (Stream<Path> paths = Files.list(directory)) {
            return paths.anyMatch(LocalModelRepository::isLegacyPlayerTexture);
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean isLegacyPlayerTexture(Path path) {
        return isLegacyPlayerTextureName(path.getFileName().toString()) && regularFile(path);
    }

    private static boolean isLegacyPlayerTextureName(String name) {
        return name.endsWith(".png") && !name.equals("arrow.png");
    }

    private static boolean regularFile(Path path) {
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(path);
    }

    static Path confine(Path root, String relative) throws IOException {
        if (relative == null || relative.isBlank()) {
            throw new IOException("Empty model path");
        }
        Path parsed;
        try {
            parsed = Path.of(relative.replace('/', java.io.File.separatorChar));
        } catch (InvalidPathException exception) {
            throw new IOException("Invalid model path", exception);
        }
        if (parsed.isAbsolute()) {
            throw new IOException("Absolute model paths are not accepted");
        }
        Path boundary = root.toAbsolutePath().normalize();
        Path resolved = boundary.resolve(parsed).normalize();
        if (!resolved.startsWith(boundary)) {
            throw new IOException("Model path escapes its catalog");
        }
        return resolved;
    }

    private static List<Path> regularFiles(Path directory) throws IOException {
        List<Path> result = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(directory)) {
            paths.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> !Files.isSymbolicLink(path)).forEach(result::add);
        }
        result.sort(Comparator.comparing(path -> slashPath(directory.relativize(path))));
        return result;
    }

    private static List<Path> directRegularFiles(Path directory) throws IOException {
        List<Path> result;
        try (Stream<Path> paths = Files.list(directory)) {
            result = paths.filter(LocalModelRepository::regularFile)
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .limit(MAX_LEGACY_FILES + 1L).toList();
        }
        if (result.size() > MAX_LEGACY_FILES) {
            throw new IOException("Legacy model contains too many files");
        }
        return result;
    }

    private static byte[] readBounded(Path file, long limit) throws IOException {
        long size = Files.size(file);
        if (size < 0 || size > limit) {
            throw new IOException("Model file exceeds " + limit + " bytes: " + file.getFileName());
        }
        return Files.readAllBytes(file);
    }

    private static String textBounded(Path file, long limit) throws IOException {
        return new String(readBounded(file, limit), StandardCharsets.UTF_8);
    }

    private static JsonObject object(JsonObject parent, String name) {
        return parent != null && parent.has(name) && parent.get(name).isJsonObject()
                ? parent.getAsJsonObject(name) : null;
    }

    private static float decimal(JsonObject source, String name, float fallback) {
        return source.has(name) ? source.get(name).getAsFloat() : fallback;
    }

    private static boolean flag(JsonObject source, String name) throws IOException {
        JsonElement value = source.get(name);
        if (value == null) {
            return false;
        }
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
            throw new IOException("Invalid model flag: " + name);
        }
        return value.getAsBoolean();
    }

    private static String string(JsonObject source, String name, String fallback) {
        return source.has(name) ? source.get(name).getAsString() : fallback;
    }

    private static String stem(String relative) {
        String name = relative.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        int extension = name.lastIndexOf('.');
        return extension < 0 ? name : name.substring(0, extension);
    }

    private static String slashPath(Path path) {
        return path.toString().replace('\\', '/');
    }

    private static long avalanche(long value) {
        value ^= value >>> 30;
        value *= 0xBF58476D1CE4E5B9L;
        value ^= value >>> 27;
        value *= 0x94D049BB133111EBL;
        return value ^ value >>> 31;
    }

    private enum ModelFormat {
        ARCHIVE,
        MANIFEST_DIRECTORY,
        LEGACY_DIRECTORY
    }

    private record LocatedModel(Path path, ModelFormat format) {
        private boolean archive() {
            return format == ModelFormat.ARCHIVE;
        }
    }
}
