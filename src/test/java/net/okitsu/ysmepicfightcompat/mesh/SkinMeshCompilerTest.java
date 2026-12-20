package net.okitsu.ysmepicfightcompat.mesh;

import net.okitsu.ysmepicfightcompat.assets.ModelBundle;
import net.okitsu.ysmepicfightcompat.geometry.BedrockGeometryParser;
import net.okitsu.ysmepicfightcompat.geometry.GeometryDocument;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import yesman.epicfight.api.client.model.VertexBuilder;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkinMeshCompilerTest {
    @ParameterizedTest
    @CsvSource({"head,true", "ysmGlowHalo,true", "head,false", "ysmGlowHalo,false"})
    void keepsCulledFlatFaceWindingsAndUvsWithoutRestoringNonCulledGlowOverdraw(
            String boneName, boolean allCutout) {
        GeometryDocument geometry = BedrockGeometryParser.parse("""
                {"minecraft:geometry":[{
                  "description":{"texture_width":32,"texture_height":32},
                  "bones":[{"name":"%s","cubes":[{
                    "origin":[0,0,0],"size":[8,8,0],
                    "uv":{"north":{"uv":[0,0],"uv_size":[8,8]},
                          "south":{"uv":[16,0],"uv_size":[8,8]}}
                  }]}]
                }]}
                """.formatted(boneName), allCutout);
        ModelBundle model = ModelBundle.remote("flat", geometry, null, 1.0F, 1.0F, "");
        model.allCutout(allCutout);

        SkinMeshCompiler.Result result = SkinMeshCompiler.compile(model);

        assertNotNull(result);
        int expectedFaces = allCutout ? 2 : 1;
        assertEquals(expectedFaces, result.faceCount());
        assertEquals(expectedFaces * 4 * 3, result.arrays().get("positions").length,
                "Coincident faces still require distinct normal/UV vertices");
        var parts = boneName.startsWith("ysmGlow") ? result.glowParts() : result.parts();
        var vertices = parts.entrySet().stream()
                .filter(entry -> entry.getKey().partName().equals(SkinMeshCompiler.BONE_PART_PREFIX + boneName))
                .findFirst().orElseThrow().getValue();
        assertEquals(expectedFaces * 6, vertices.size());
        for (int triangle = 0; triangle < vertices.size(); triangle += 3) {
            Vector3f first = vector(result.arrays().get("positions"), vertices.get(triangle).position);
            Vector3f second = vector(result.arrays().get("positions"), vertices.get(triangle + 1).position);
            Vector3f third = vector(result.arrays().get("positions"), vertices.get(triangle + 2).position);
            Vector3f normal = vector(result.arrays().get("normals"), vertices.get(triangle).normal);
            assertTrue(second.sub(first).cross(third.sub(first)).dot(normal) > 0.0F,
                    "Each compiled triangle must retain its authored winding");
        }
        for (var vertex : vertices) {
            float normalZ = result.arrays().get("normals")[vertex.normal * 3 + 2].floatValue();
            float u = result.arrays().get("uvs")[vertex.uv * 2].floatValue();
            assertEquals(1.0F, Math.abs(normalZ));
            assertTrue(normalZ < 0.0F ? u <= 0.25F : u >= 0.5F,
                    "Front and back must use their own UV rectangles");
        }
    }

    @Test
    void scalesPositionsWithoutChangingNormalsOrUvs() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone head = new GeometryDocument.Bone("head");
        head.faces().add(new GeometryDocument.Face(new Vector3f[]{
                new Vector3f(1, 2, 3), new Vector3f(4, 5, 6),
                new Vector3f(7, 8, 9), new Vector3f(10, 11, 12)},
                new float[][]{{0.1F, 0.2F}, {0.3F, 0.2F},
                        {0.3F, 0.4F}, {0.1F, 0.4F}},
                new Vector3f(0.25F, 0.5F, 0.75F)));
        geometry.add(head);
        geometry.linkHierarchy();
        ModelBundle model = ModelBundle.remote("test", geometry, null, 2.0F, 3.0F, "");

        SkinMeshCompiler.Result result = SkinMeshCompiler.compile(model);

        assertNotNull(result);
        Number[] positions = result.arrays().get("positions");
        Number[] normals = result.arrays().get("normals");
        Number[] uvs = result.arrays().get("uvs");
        assertEquals(2.0F, positions[0].floatValue());
        assertEquals(6.0F, positions[1].floatValue());
        assertEquals(6.0F, positions[2].floatValue());
        assertEquals(0.25F, normals[0].floatValue());
        assertEquals(0.5F, normals[1].floatValue());
        assertEquals(0.75F, normals[2].floatValue());
        assertEquals(0.1F, uvs[0].floatValue());
        assertEquals(0.2F, uvs[1].floatValue());
        assertEquals(1, result.faceCount());
        assertEquals(1, result.auxiliaryBones().entries().size());
        assertEquals(HumanoidRig.EPIC_JOINT_COUNT,
                result.arrays().get("vindices")[0].intValue());
    }

    @Test
    void assignsEveryModelBoneADistinctPrivatePoseIndex() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone head = faceBone("head");
        GeometryDocument.Bone ear = faceBone("ear");
        ear.parentName("head");
        GeometryDocument.Bone tail = faceBone("tail");
        tail.parentName("body");
        GeometryDocument.Bone body = faceBone("body");
        geometry.add(head);
        geometry.add(ear);
        geometry.add(body);
        geometry.add(tail);
        geometry.linkHierarchy();
        ModelBundle model = ModelBundle.remote("test", geometry, null, 1.0F, 1.0F, "");

        SkinMeshCompiler.Result result = SkinMeshCompiler.compile(model);

        assertNotNull(result);
        assertEquals(4, result.auxiliaryBones().entries().size());
        Number[] influences = result.arrays().get("vindices");
        assertEquals(HumanoidRig.EPIC_JOINT_COUNT, influences[0].intValue());
        assertEquals(HumanoidRig.EPIC_JOINT_COUNT + 1, influences[4 * 2].intValue());
        assertEquals(HumanoidRig.EPIC_JOINT_COUNT + 2, influences[8 * 2].intValue());
        assertEquals(HumanoidRig.EPIC_JOINT_COUNT + 3, influences[12 * 2].intValue());
    }

    @Test
    void separatesOnlyCaseSensitiveGlowBonesWithoutInheritingToChildren() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone glow = faceBone("ysmGlowEyes");
        GeometryDocument.Bone child = faceBone("eyeHighlight");
        child.parentName("ysmGlowEyes");
        GeometryDocument.Bone wrongCase = faceBone("YsmGlowHalo");
        geometry.add(glow);
        geometry.add(child);
        geometry.add(wrongCase);
        geometry.linkHierarchy();
        ModelBundle model = ModelBundle.remote("test", geometry, null, 1.0F, 1.0F, "");

        SkinMeshCompiler.Result result = SkinMeshCompiler.compile(model);

        assertNotNull(result);
        Set<String> baseParts = partNames(result.parts());
        Set<String> glowParts = partNames(result.glowParts());
        assertTrue(glowParts.contains(SkinMeshCompiler.BONE_PART_PREFIX + "ysmGlowEyes"));
        assertFalse(glowParts.contains(SkinMeshCompiler.BONE_PART_PREFIX + "eyeHighlight"));
        assertTrue(baseParts.contains(SkinMeshCompiler.BONE_PART_PREFIX + "eyeHighlight"));
        assertTrue(baseParts.contains(SkinMeshCompiler.BONE_PART_PREFIX + "YsmGlowHalo"));
        assertEquals(3, result.faceCount());
    }

    @Test
    void supportsModelsWithNoGlowOrOnlyGlowGeometry() {
        GeometryDocument ordinaryGeometry = new GeometryDocument();
        ordinaryGeometry.add(faceBone("head"));
        ordinaryGeometry.linkHierarchy();
        GeometryDocument glowGeometry = new GeometryDocument();
        glowGeometry.add(faceBone("ysmGlowBody"));
        glowGeometry.linkHierarchy();

        SkinMeshCompiler.Result ordinary = SkinMeshCompiler.compile(ModelBundle.remote(
                "ordinary", ordinaryGeometry, null, 1.0F, 1.0F, ""));
        SkinMeshCompiler.Result glow = SkinMeshCompiler.compile(ModelBundle.remote(
                "glow", glowGeometry, null, 1.0F, 1.0F, ""));

        assertNotNull(ordinary);
        assertNotNull(glow);
        assertTrue(ordinary.glowParts().isEmpty());
        assertTrue(partNames(ordinary.parts()).contains(
                SkinMeshCompiler.BONE_PART_PREFIX + "head"));
        assertTrue(partNames(glow.parts()).stream().noneMatch(
                name -> name.startsWith(SkinMeshCompiler.BONE_PART_PREFIX)));
        assertEquals(Set.of(SkinMeshCompiler.BONE_PART_PREFIX + "ysmGlowBody"),
                partNames(glow.glowParts()));
    }

    @Test
    void compactsGlowSubmeshVerticesWithoutDuplicatingBaseGeometryOrAlteringBoneJoints() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone body = new GeometryDocument.Bone("body");
        for (int i = 0; i < 500; i++) {
            float offset = i * 2.0F;
            body.faces().add(new GeometryDocument.Face(new Vector3f[]{
                    new Vector3f(offset, 0, 0), new Vector3f(offset + 1, 0, 0),
                    new Vector3f(offset + 1, 1, 0), new Vector3f(offset, 1, 0)},
                    new float[][]{{0.0F, 0.0F}, {0.25F, 0.0F}, {0.25F, 0.25F}, {0.0F, 0.25F}},
                    new Vector3f(0, 0, 1)));
        }
        GeometryDocument.Bone glowEyes = new GeometryDocument.Bone("ysmGlowEyes");
        glowEyes.parentName("body");
        glowEyes.faces().add(new GeometryDocument.Face(new Vector3f[]{
                new Vector3f(-2, 24, -4), new Vector3f(-1, 24, -4),
                new Vector3f(-1, 25, -4), new Vector3f(-2, 25, -4)},
                new float[][]{{0.5F, 0.1F}, {0.6F, 0.1F}, {0.6F, 0.2F}, {0.5F, 0.2F}},
                new Vector3f(0, 0, -1)));
        glowEyes.faces().add(new GeometryDocument.Face(new Vector3f[]{
                new Vector3f(1, 24, -4), new Vector3f(2, 24, -4),
                new Vector3f(2, 25, -4), new Vector3f(1, 25, -4)},
                new float[][]{{0.7F, 0.1F}, {0.8F, 0.1F}, {0.8F, 0.2F}, {0.7F, 0.2F}},
                new Vector3f(0, 1, 0)));
        geometry.add(body);
        geometry.add(glowEyes);
        geometry.linkHierarchy();

        ModelBundle model = ModelBundle.remote("mixed_glow", geometry, null, 2.0F, 3.0F, "");
        SkinMeshCompiler.Result result = SkinMeshCompiler.compile(model);
        assertNotNull(result);
        assertEquals(502, result.faceCount());
        assertEquals(2008 * 3, result.arrays().get("positions").length);

        SkinMeshCompiler.SubmeshData compact =
                SkinMeshCompiler.compactSubmesh(result.arrays(), result.glowParts());
        assertEquals(8 * 3, compact.arrays().get("positions").length,
                "Compacted glow submesh must retain only glow vertices");
        assertEquals(8, compact.arrays().get("vcounts").length);
        assertEquals(8 * 2, compact.arrays().get("vindices").length);

        int expectedGlowJoint = result.auxiliaryBones().poseIndexFor(glowEyes);
        Number[] compactInfluences = compact.arrays().get("vindices");
        for (int v = 0; v < 8; v++) {
            assertEquals(1, compact.arrays().get("vcounts")[v].intValue());
            assertEquals(expectedGlowJoint, compactInfluences[v * 2].intValue());
            assertEquals(0, compactInfluences[v * 2 + 1].intValue());
        }

        List<VertexBuilder> origVertices = result.glowParts().values().iterator().next();
        List<VertexBuilder> compactVertices = compact.parts().values().iterator().next();
        assertEquals(origVertices.size(), compactVertices.size());
        for (int i = 0; i < origVertices.size(); i++) {
            VertexBuilder orig = origVertices.get(i);
            VertexBuilder remapped = compactVertices.get(i);
            assertEquals(vector(result.arrays().get("positions"), orig.position),
                    vector(compact.arrays().get("positions"), remapped.position));
            assertEquals(vector(result.arrays().get("normals"), orig.normal),
                    vector(compact.arrays().get("normals"), remapped.normal));
            assertEquals(result.arrays().get("uvs")[orig.uv * 2].floatValue(),
                    compact.arrays().get("uvs")[remapped.uv * 2].floatValue());
            assertEquals(result.arrays().get("uvs")[orig.uv * 2 + 1].floatValue(),
                    compact.arrays().get("uvs")[remapped.uv * 2 + 1].floatValue());
        }

        // Glow-only models already use 100% of compiled vertices and must short-circuit without copying.
        GeometryDocument glowOnlyDoc = new GeometryDocument();
        glowOnlyDoc.add(faceBone("ysmGlowOnly"));
        glowOnlyDoc.linkHierarchy();
        SkinMeshCompiler.Result glowOnly = SkinMeshCompiler.compile(
                ModelBundle.remote("glow_only", glowOnlyDoc, null, 1.0F, 1.0F, ""));
        assertNotNull(glowOnly);
        SkinMeshCompiler.SubmeshData identitySubmesh =
                SkinMeshCompiler.compactSubmesh(glowOnly.arrays(), glowOnly.glowParts());
        assertSame(glowOnly.arrays(), identitySubmesh.arrays());
        assertSame(glowOnly.glowParts(), identitySubmesh.parts());
    }

    @Test
    void deduplicatesSharedVerticesAcrossLargeHashTableRehashes() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone ribbon = new GeometryDocument.Bone("ribbon");
        int quads = 400;
        for (int i = 0; i < quads; i++) {
            float x0 = i;
            float x1 = i + 1;
            ribbon.faces().add(new GeometryDocument.Face(new Vector3f[]{
                    new Vector3f(x0, 0, 0), new Vector3f(x1, 0, 0),
                    new Vector3f(x1, 1, 0), new Vector3f(x0, 1, 0)},
                    new float[][]{{0.25F, 0.25F}, {0.25F, 0.25F}, {0.25F, 0.5F}, {0.25F, 0.5F}},
                    new Vector3f(0, 0, 1)));
        }
        geometry.add(ribbon);
        geometry.linkHierarchy();

        SkinMeshCompiler.Result result = SkinMeshCompiler.compile(
                ModelBundle.remote("ribbon_strip", geometry, null, 1.0F, 1.0F, ""));
        assertNotNull(result);
        assertEquals(quads, result.faceCount());
        // A connected strip of N quads with matching normal and edge UVs has (N + 1) * 2 unique vertices.
        assertEquals((quads + 1) * 2 * 3, result.arrays().get("positions").length);
        List<VertexBuilder> builders = result.parts().entrySet().stream()
                .filter(e -> e.getKey().partName().equals(SkinMeshCompiler.BONE_PART_PREFIX + "ribbon"))
                .findFirst().orElseThrow().getValue();
        assertEquals(quads * 6, builders.size());
        for (int q = 0; q < quads - 1; q++) {
            assertEquals(builders.get(q * 6 + 1).position, builders.get((q + 1) * 6).position,
                    "Shared bottom-edge corner must deduplicate across hash table resizes");
            assertEquals(builders.get(q * 6 + 2).position, builders.get((q + 1) * 6 + 4).position,
                    "Shared top-edge corner must deduplicate across hash table resizes");
        }
    }

    private static Set<String> partNames(
            java.util.Map<yesman.epicfight.api.client.model.MeshPartDefinition,
                    java.util.List<yesman.epicfight.api.client.model.VertexBuilder>> parts) {
        return parts.keySet().stream()
                .map(yesman.epicfight.api.client.model.MeshPartDefinition::partName)
                .filter(name -> name.startsWith(SkinMeshCompiler.BONE_PART_PREFIX))
                .collect(Collectors.toSet());
    }

    private static GeometryDocument.Bone faceBone(String name) {
        GeometryDocument.Bone bone = new GeometryDocument.Bone(name);
        bone.faces().add(new GeometryDocument.Face(new Vector3f[]{
                new Vector3f(0, 0, 0), new Vector3f(1, 0, 0),
                new Vector3f(1, 1, 0), new Vector3f(0, 1, 0)},
                new float[][]{{0, 0}, {1, 0}, {1, 1}, {0, 1}},
                new Vector3f(0, 0, 1)));
        return bone;
    }

    private static Vector3f vector(Number[] values, int index) {
        return new Vector3f(values[index * 3].floatValue(),
                values[index * 3 + 1].floatValue(), values[index * 3 + 2].floatValue());
    }
}
