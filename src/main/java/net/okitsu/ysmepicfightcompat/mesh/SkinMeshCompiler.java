package net.okitsu.ysmepicfightcompat.mesh;

import net.okitsu.ysmepicfightcompat.assets.ModelBundle;
import net.okitsu.ysmepicfightcompat.geometry.GeometryDocument;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import yesman.epicfight.api.client.model.MeshPartDefinition;
import yesman.epicfight.api.client.model.VertexBuilder;
import yesman.epicfight.api.client.model.transformer.VanillaModelTransformer.VanillaMeshPartDefinition;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bakes model faces into the array layout consumed by Epic Fight's HumanoidMesh. */
public final class SkinMeshCompiler {
    public static final String BONE_PART_PREFIX = "ysm-bone/";
    private static final List<String> VANILLA_PARTS = List.of(
            "head", "torso", "leftArm", "rightArm", "leftLeg", "rightLeg",
            "hat", "jacket", "leftSleeve", "rightSleeve", "leftPants", "rightPants");
    private static final Float WEIGHT_ONE = 1.0F;
    private static final Integer ZERO = 0;
    private static final Integer ONE = 1;

    public record Result(Map<String, Number[]> arrays,
                         Map<MeshPartDefinition, List<VertexBuilder>> parts,
                         Map<MeshPartDefinition, List<VertexBuilder>> glowParts,
                         AuxiliaryBoneLayout auxiliaryBones,
                         int faceCount) {
    }

    /** Compact vertex arrays and remapped part indices for a subset mesh such as {@code glowMesh}. */
    public record SubmeshData(Map<String, Number[]> arrays,
                              Map<MeshPartDefinition, List<VertexBuilder>> parts) {
    }

    private record Visit(GeometryDocument.Bone bone, Matrix4f parentTransform) {
    }

    private SkinMeshCompiler() {
    }

    public static Result compile(ModelBundle model) {
        GeometryDocument geometry = model.geometry();
        if (geometry == null) {
            return null;
        }
        int estimatedFaces = countFaces(geometry);
        if (estimatedFaces == 0) {
            return null;
        }
        Accumulator output = new Accumulator(estimatedFaces);
        AuxiliaryBoneLayout auxiliaryBones = AuxiliaryBoneLayout.create(
                geometry, model.widthScale(), model.heightScale());
        ArrayDeque<Visit> pending = new ArrayDeque<>();
        List<GeometryDocument.Bone> roots = geometry.roots();
        for (int index = roots.size() - 1; index >= 0; index--) {
            pending.push(new Visit(roots.get(index), new Matrix4f()));
        }
        while (!pending.isEmpty()) {
            Visit visit = pending.pop();
            Matrix4f transform = bindTransform(visit.parentTransform(), visit.bone());
            output.append(visit.bone(), transform, auxiliaryBones,
                    model.widthScale(), model.heightScale());
            List<GeometryDocument.Bone> children = visit.bone().children();
            for (int index = children.size() - 1; index >= 0; index--) {
                pending.push(new Visit(children.get(index), transform));
            }
        }
        return output.finish(auxiliaryBones);
    }

    /**
     * Extracts only the vertices referenced by {@code submeshParts} so auxiliary submeshes
     * (such as {@code glowMesh}) do not duplicate or upload the entire base model's vertex buffer.
     */
    public static SubmeshData compactSubmesh(
            Map<String, Number[]> arrays,
            Map<MeshPartDefinition, List<VertexBuilder>> submeshParts) {
        if (arrays == null || submeshParts == null || submeshParts.isEmpty()) {
            return new SubmeshData(Map.of(), Map.of());
        }
        Number[] positions = arrays.get("positions");
        Number[] normals = arrays.get("normals");
        Number[] uvs = arrays.get("uvs");
        Number[] vcounts = arrays.get("vcounts");
        Number[] vindices = arrays.get("vindices");
        Number[] weights = arrays.get("weights");
        if (positions == null || normals == null || uvs == null
                || vcounts == null || vindices == null || weights == null) {
            return new SubmeshData(arrays, submeshParts);
        }

        int totalPositions = positions.length / 3;
        int totalNormals = normals.length / 3;
        int totalUvs = uvs.length / 2;
        if (totalPositions == 0) {
            return new SubmeshData(arrays, submeshParts);
        }

        IntRemap posRemap = new IntRemap(totalPositions);
        IntRemap normRemap = new IntRemap(totalNormals);
        IntRemap uvRemap = new IntRemap(totalUvs);
        boolean identity = true;

        for (List<VertexBuilder> builders : submeshParts.values()) {
            for (int i = 0, size = builders.size(); i < size; i++) {
                VertexBuilder vb = builders.get(i);
                int newPos = posRemap.remap(vb.position);
                int newUv = uvRemap.remap(vb.uv);
                int newNorm = normRemap.remap(vb.normal);
                if (newPos != vb.position || newUv != vb.uv || newNorm != vb.normal) {
                    identity = false;
                }
            }
        }

        if (posRemap.count == 0) {
            return new SubmeshData(arrays, submeshParts);
        }
        if (identity && posRemap.count == totalPositions
                && normRemap.count == totalNormals
                && uvRemap.count == totalUvs) {
            return new SubmeshData(arrays, submeshParts);
        }

        Float[] compactPositions = new Float[posRemap.count * 3];
        for (int newIdx = 0; newIdx < posRemap.count; newIdx++) {
            int oldBase = posRemap.oldByNew[newIdx] * 3;
            int newBase = newIdx * 3;
            compactPositions[newBase] = asFloat(positions[oldBase]);
            compactPositions[newBase + 1] = asFloat(positions[oldBase + 1]);
            compactPositions[newBase + 2] = asFloat(positions[oldBase + 2]);
        }

        Float[] compactNormals = new Float[normRemap.count * 3];
        for (int newIdx = 0; newIdx < normRemap.count; newIdx++) {
            int oldBase = normRemap.oldByNew[newIdx] * 3;
            int newBase = newIdx * 3;
            compactNormals[newBase] = asFloat(normals[oldBase]);
            compactNormals[newBase + 1] = asFloat(normals[oldBase + 1]);
            compactNormals[newBase + 2] = asFloat(normals[oldBase + 2]);
        }

        Float[] compactUvs = new Float[uvRemap.count * 2];
        for (int newIdx = 0; newIdx < uvRemap.count; newIdx++) {
            int oldBase = uvRemap.oldByNew[newIdx] * 2;
            int newBase = newIdx * 2;
            compactUvs[newBase] = asFloat(uvs[oldBase]);
            compactUvs[newBase + 1] = asFloat(uvs[oldBase + 1]);
        }

        Integer[] compactVcounts = new Integer[posRemap.count];
        Integer[] compactVindices;
        if (vindices.length == vcounts.length * 2 && allSingleInfluence(vcounts)) {
            Arrays.fill(compactVcounts, ONE);
            compactVindices = new Integer[posRemap.count * 2];
            for (int newIdx = 0; newIdx < posRemap.count; newIdx++) {
                int oldBase = posRemap.oldByNew[newIdx] * 2;
                int newBase = newIdx * 2;
                compactVindices[newBase] = asInteger(vindices[oldBase]);
                compactVindices[newBase + 1] = asInteger(vindices[oldBase + 1]);
            }
        } else {
            int[] offsets = new int[vcounts.length];
            int running = 0;
            for (int i = 0; i < vcounts.length; i++) {
                offsets[i] = running;
                running += vcounts[i].intValue() * 2;
            }
            int totalEntries = 0;
            for (int newIdx = 0; newIdx < posRemap.count; newIdx++) {
                int c = vcounts[posRemap.oldByNew[newIdx]].intValue();
                compactVcounts[newIdx] = Integer.valueOf(c);
                totalEntries += c * 2;
            }
            compactVindices = new Integer[totalEntries];
            int cursor = 0;
            for (int newIdx = 0; newIdx < posRemap.count; newIdx++) {
                int oldIdx = posRemap.oldByNew[newIdx];
                int len = compactVcounts[newIdx].intValue() * 2;
                int srcOff = offsets[oldIdx];
                for (int k = 0; k < len; k++) {
                    compactVindices[cursor++] = asInteger(vindices[srcOff + k]);
                }
            }
        }

        Map<String, Number[]> compactArrays = new LinkedHashMap<>(8);
        compactArrays.put("positions", compactPositions);
        compactArrays.put("normals", compactNormals);
        compactArrays.put("uvs", compactUvs);
        compactArrays.put("vcounts", compactVcounts);
        compactArrays.put("vindices", compactVindices);
        compactArrays.put("weights", weights);

        Map<MeshPartDefinition, List<VertexBuilder>> compactParts =
                new LinkedHashMap<>(submeshParts.size() * 2);
        for (Map.Entry<MeshPartDefinition, List<VertexBuilder>> entry : submeshParts.entrySet()) {
            List<VertexBuilder> builders = entry.getValue();
            if (builders.isEmpty()) {
                compactParts.put(entry.getKey(), List.of());
                continue;
            }
            int[] remapped = new int[builders.size() * 3];
            for (int i = 0, size = builders.size(); i < size; i++) {
                VertexBuilder vb = builders.get(i);
                int dst = i * 3;
                remapped[dst] = posRemap.mapped(vb.position);
                remapped[dst + 1] = uvRemap.mapped(vb.uv);
                remapped[dst + 2] = normRemap.mapped(vb.normal);
            }
            compactParts.put(entry.getKey(), VertexBuilder.create(remapped));
        }
        return new SubmeshData(Map.copyOf(compactArrays), Map.copyOf(compactParts));
    }

    public static String partName(GeometryDocument.Bone bone) {
        return BONE_PART_PREFIX + bone.name();
    }

    private static int countFaces(GeometryDocument geometry) {
        int total = 0;
        for (GeometryDocument.Bone bone : geometry.bones().values()) {
            total += bone.faces().size();
        }
        return total;
    }

    private static Float asFloat(Number value) {
        return value instanceof Float f ? f : Float.valueOf(value.floatValue());
    }

    private static Integer asInteger(Number value) {
        return value instanceof Integer i ? i : Integer.valueOf(value.intValue());
    }

    private static boolean allSingleInfluence(Number[] vcounts) {
        for (Number count : vcounts) {
            if (count.intValue() != 1) {
                return false;
            }
        }
        return true;
    }

    private static Matrix4f bindTransform(Matrix4f parent, GeometryDocument.Bone bone) {
        return new Matrix4f(parent)
                .translate(bone.pivotX(), bone.pivotY(), bone.pivotZ())
                .rotateZ(bone.rotationZ()).rotateY(bone.rotationY()).rotateX(bone.rotationX())
                .translate(-bone.pivotX(), -bone.pivotY(), -bone.pivotZ());
    }

    private static final class IntRemap {
        private final int[] newByOld;
        private int[] oldByNew;
        private int count;

        private IntRemap(int domainSize) {
            this.newByOld = new int[Math.max(1, domainSize)];
            Arrays.fill(this.newByOld, -1);
            this.oldByNew = new int[Math.min(Math.max(16, domainSize), 256)];
        }

        private int remap(int oldIndex) {
            int mapped = newByOld[oldIndex];
            if (mapped >= 0) {
                return mapped;
            }
            int assigned = count++;
            newByOld[oldIndex] = assigned;
            if (assigned >= oldByNew.length) {
                oldByNew = Arrays.copyOf(oldByNew, oldByNew.length * 2);
            }
            oldByNew[assigned] = oldIndex;
            return assigned;
        }

        private int mapped(int oldIndex) {
            return newByOld[oldIndex];
        }
    }

    private static final class IntBufferList {
        private int[] data;
        private int size;

        private IntBufferList(int initialCapacity) {
            this.data = new int[Math.max(18, initialCapacity)];
        }

        private void appendTriangle(int a, int b, int c) {
            if (size + 9 > data.length) {
                data = Arrays.copyOf(data, Math.max(data.length * 2, size + 9));
            }
            int cursor = size;
            data[cursor] = a;
            data[cursor + 1] = a;
            data[cursor + 2] = a;
            data[cursor + 3] = b;
            data[cursor + 4] = b;
            data[cursor + 5] = b;
            data[cursor + 6] = c;
            data[cursor + 7] = c;
            data[cursor + 8] = c;
            size = cursor + 9;
        }

        private int[] toArray() {
            return Arrays.copyOf(data, size);
        }
    }

    private static final class Accumulator {
        private float[] positions;
        private float[] normals;
        private float[] textureCoordinates;
        private int[] joints;
        private int[] keyStorage;
        private int vertexCount;

        private int[] tableSlots;
        private int tableMask;
        private int resizeThreshold;

        private final Map<String, IntBufferList> trianglesByPart = new LinkedHashMap<>();
        private final Map<String, IntBufferList> glowTrianglesByPart = new LinkedHashMap<>();
        private final Vector3f positionScratch = new Vector3f();
        private final Vector3f normalScratch = new Vector3f();
        private final int[] cornerScratch = new int[4];
        private int faces;

        private Accumulator(int estimatedFaces) {
            int initialVertices = Math.max(64, Math.min(estimatedFaces * 3, 65_536));
            positions = new float[initialVertices * 3];
            normals = new float[initialVertices * 3];
            textureCoordinates = new float[initialVertices * 2];
            joints = new int[initialVertices];
            keyStorage = new int[initialVertices * 9];

            int tableCapacity = tablePowerOfTwo(initialVertices);
            tableSlots = new int[tableCapacity];
            Arrays.fill(tableSlots, -1);
            tableMask = tableCapacity - 1;
            resizeThreshold = (int) (tableCapacity * 0.7F);
        }

        private static int tablePowerOfTwo(int expectedItems) {
            long target = Math.max(128L, (long) expectedItems * 2L);
            if (target >= (1L << 30)) {
                return 1 << 30;
            }
            int highest = Integer.highestOneBit((int) (target - 1));
            return highest << 1;
        }

        private void append(GeometryDocument.Bone bone, Matrix4f transform,
                            AuxiliaryBoneLayout auxiliaryBones,
                            float horizontalScale, float verticalScale) {
            List<GeometryDocument.Face> boneFaces = bone.faces();
            if (boneFaces.isEmpty()) {
                return;
            }
            int joint = auxiliaryBones.poseIndexFor(bone);
            Map<String, IntBufferList> target = bone.name().startsWith("ysmGlow")
                    ? glowTrianglesByPart : trianglesByPart;
            IntBufferList triangles = target.computeIfAbsent(
                    partName(bone), ignored -> new IntBufferList(boneFaces.size() * 18));
            for (int faceIdx = 0, faceTotal = boneFaces.size(); faceIdx < faceTotal; faceIdx++) {
                GeometryDocument.Face face = boneFaces.get(faceIdx);
                faces++;
                normalScratch.set(face.normal()).mulDirection(transform);
                float nx = normalScratch.x();
                float ny = normalScratch.y();
                float nz = normalScratch.z();
                int knx = Math.round(nx * 100.0F);
                int kny = Math.round(ny * 100.0F);
                int knz = Math.round(nz * 100.0F);

                Vector3f[] facePositions = face.positions();
                float[][] faceUvs = face.textureCoordinates();
                for (int index = 0; index < 4; index++) {
                    positionScratch.set(facePositions[index])
                            .mulPosition(transform)
                            .mul(horizontalScale, verticalScale, horizontalScale);
                    float[] uv = faceUvs[index];
                    cornerScratch[index] = vertex(
                            positionScratch.x(), positionScratch.y(), positionScratch.z(),
                            nx, ny, nz, knx, kny, knz,
                            uv[0], uv[1], joint);
                }
                triangles.appendTriangle(cornerScratch[0], cornerScratch[1], cornerScratch[2]);
                triangles.appendTriangle(cornerScratch[2], cornerScratch[3], cornerScratch[0]);
            }
        }

        private int vertex(float px, float py, float pz,
                           float nx, float ny, float nz,
                           int knx, int kny, int knz,
                           float u, float v, int joint) {
            int kx = Math.round(px * 1000.0F);
            int ky = Math.round(py * 1000.0F);
            int kz = Math.round(pz * 1000.0F);
            int ku = Math.round(u * 4096.0F);
            int kv = Math.round(v * 4096.0F);

            int hash = mixHash(kx, ky, kz, knx, kny, knz, ku, kv, joint);
            int slot = hash & tableMask;
            while (true) {
                int existing = tableSlots[slot];
                if (existing < 0) {
                    break;
                }
                int keyBase = existing * 9;
                if (keyStorage[keyBase] == kx
                        && keyStorage[keyBase + 1] == ky
                        && keyStorage[keyBase + 2] == kz
                        && keyStorage[keyBase + 3] == knx
                        && keyStorage[keyBase + 4] == kny
                        && keyStorage[keyBase + 5] == knz
                        && keyStorage[keyBase + 6] == ku
                        && keyStorage[keyBase + 7] == kv
                        && keyStorage[keyBase + 8] == joint) {
                    return existing;
                }
                slot = (slot + 1) & tableMask;
            }

            int index = vertexCount;
            if (index >= joints.length) {
                growVertexBuffers();
            }
            int posBase = index * 3;
            positions[posBase] = px;
            positions[posBase + 1] = py;
            positions[posBase + 2] = pz;
            normals[posBase] = nx;
            normals[posBase + 1] = ny;
            normals[posBase + 2] = nz;
            int uvBase = index * 2;
            textureCoordinates[uvBase] = u;
            textureCoordinates[uvBase + 1] = v;
            joints[index] = joint;

            int keyBase = index * 9;
            keyStorage[keyBase] = kx;
            keyStorage[keyBase + 1] = ky;
            keyStorage[keyBase + 2] = kz;
            keyStorage[keyBase + 3] = knx;
            keyStorage[keyBase + 4] = kny;
            keyStorage[keyBase + 5] = knz;
            keyStorage[keyBase + 6] = ku;
            keyStorage[keyBase + 7] = kv;
            keyStorage[keyBase + 8] = joint;

            tableSlots[slot] = index;
            vertexCount = index + 1;
            if (vertexCount >= resizeThreshold) {
                rehash();
            }
            return index;
        }

        private static int mixHash(int kx, int ky, int kz,
                                   int knx, int kny, int knz,
                                   int ku, int kv, int joint) {
            int h = kx * 31 + ky;
            h = h * 31 + kz;
            h = h * 31 + knx;
            h = h * 31 + kny;
            h = h * 31 + knz;
            h = h * 31 + ku;
            h = h * 31 + kv;
            h = h * 31 + joint;
            h ^= (h >>> 16);
            return h * 0x85EBCA6B ^ ((h * 0x85EBCA6B) >>> 13);
        }

        private void growVertexBuffers() {
            int next = joints.length * 2;
            positions = Arrays.copyOf(positions, next * 3);
            normals = Arrays.copyOf(normals, next * 3);
            textureCoordinates = Arrays.copyOf(textureCoordinates, next * 2);
            joints = Arrays.copyOf(joints, next);
            keyStorage = Arrays.copyOf(keyStorage, next * 9);
        }

        private void rehash() {
            int nextCapacity = tableSlots.length << 1;
            if (nextCapacity <= 0) {
                return;
            }
            int[] nextSlots = new int[nextCapacity];
            Arrays.fill(nextSlots, -1);
            int nextMask = nextCapacity - 1;
            for (int i = 0; i < vertexCount; i++) {
                int base = i * 9;
                int hash = mixHash(
                        keyStorage[base], keyStorage[base + 1], keyStorage[base + 2],
                        keyStorage[base + 3], keyStorage[base + 4], keyStorage[base + 5],
                        keyStorage[base + 6], keyStorage[base + 7], keyStorage[base + 8]);
                int slot = hash & nextMask;
                while (nextSlots[slot] >= 0) {
                    slot = (slot + 1) & nextMask;
                }
                nextSlots[slot] = i;
            }
            tableSlots = nextSlots;
            tableMask = nextMask;
            resizeThreshold = (int) (nextCapacity * 0.7F);
        }

        private Result finish(AuxiliaryBoneLayout auxiliaryBones) {
            if (vertexCount == 0) {
                return null;
            }
            Float[] boxedPositions = boxFloats(positions, vertexCount * 3);
            Float[] boxedNormals = boxFloats(normals, vertexCount * 3);
            Float[] boxedUvs = boxFloats(textureCoordinates, vertexCount * 2);
            Integer[] boxedCounts = new Integer[vertexCount];
            Arrays.fill(boxedCounts, ONE);
            Integer[] boxedInfluences = new Integer[vertexCount * 2];
            for (int i = 0; i < vertexCount; i++) {
                int dst = i * 2;
                boxedInfluences[dst] = Integer.valueOf(joints[i]);
                boxedInfluences[dst + 1] = ZERO;
            }

            Map<String, Number[]> arrays = new LinkedHashMap<>(8);
            arrays.put("positions", boxedPositions);
            arrays.put("normals", boxedNormals);
            arrays.put("uvs", boxedUvs);
            arrays.put("vcounts", boxedCounts);
            arrays.put("vindices", boxedInfluences);
            arrays.put("weights", new Float[]{WEIGHT_ONE});

            Map<MeshPartDefinition, List<VertexBuilder>> parts =
                    new LinkedHashMap<>((VANILLA_PARTS.size() + trianglesByPart.size()) * 2);
            for (String part : VANILLA_PARTS) {
                parts.put(VanillaMeshPartDefinition.of(part), List.of());
            }
            trianglesByPart.forEach((name, indices) -> parts.put(
                    VanillaMeshPartDefinition.of(name), VertexBuilder.create(indices.toArray())));

            Map<MeshPartDefinition, List<VertexBuilder>> glowParts =
                    new LinkedHashMap<>(Math.max(4, glowTrianglesByPart.size() * 2));
            glowTrianglesByPart.forEach((name, indices) -> glowParts.put(
                    VanillaMeshPartDefinition.of(name), VertexBuilder.create(indices.toArray())));
            return new Result(Map.copyOf(arrays), Map.copyOf(parts),
                    Map.copyOf(glowParts), auxiliaryBones, faces);
        }

        private static Float[] boxFloats(float[] source, int length) {
            Float[] boxed = new Float[length];
            for (int i = 0; i < length; i++) {
                boxed[i] = Float.valueOf(source[i]);
            }
            return boxed;
        }
    }
}
