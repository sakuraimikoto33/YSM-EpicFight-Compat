package net.okitsu.ysmepicfightcompat.animation;

import com.google.gson.JsonParser;
import net.minecraft.world.InteractionHand;
import net.okitsu.ysmepicfightcompat.geometry.GeometryDocument;
import net.okitsu.ysmepicfightcompat.mesh.AuxiliaryBoneLayout;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import yesman.epicfight.api.utils.math.OpenMatrix4f;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Phase3BakeAndDeliveryOptimizationTest {
    @Test
    void verifiesGlowSubmeshCompactionAndServerDeliveryBytecodeContracts() throws IOException {
        List<String> meshInitCalls = methodCalls(
                "net/okitsu/ysmepicfightcompat/mesh/CompatHumanoidMesh", "<init>");
        assertTrue(meshInitCalls.contains(
                "net/okitsu/ysmepicfightcompat/mesh/SkinMeshCompiler#compactSubmesh"),
                "CompatHumanoidMesh constructor must compact glow submesh vertices");

        List<String> serverEncodedCalls = methodCalls(
                "net/okitsu/ysmepicfightcompat/network/geometry/ServerModelTransfers", "encoded");
        assertTrue(serverEncodedCalls.contains(
                "net/okitsu/ysmepicfightcompat/assets/LocalModelRepository#loadWithDigest"),
                "ServerModelTransfers.encoded must use single-pass loadWithDigest on cache miss");
        assertFalse(serverEncodedCalls.contains(
                "net/okitsu/ysmepicfightcompat/assets/LocalModelRepository#load"),
                "ServerModelTransfers.encoded must not re-read/decrypt via legacy two-pass load()");

        List<String> serverTickCalls = methodCalls(
                "net/okitsu/ysmepicfightcompat/network/geometry/ServerModelTransfers", "tick");
        assertTrue(serverTickCalls.contains(
                "net/okitsu/ysmepicfightcompat/network/geometry/ServerModelTransfers#drainPackets"),
                "ServerModelTransfers.tick must share bounded packet draining with drainImmediate");
    }
    @Test
    void defaultPoseVisibilityHandoffMatchesStandaloneCustomHeldItemPolicyAndRejectsMutatedMaps() {
        GeometryDocument geometry = weaponAndShieldRig();
        AnimationClip script = BedrockAnimationParser.parse("pre_parallel0",
                JsonParser.parseString("""
                        {"bones":{"molang":{"rotation":["v.hide_weapons=1",0,0]}}}
                        """).getAsJsonObject());
        AnimationClip form = BedrockAnimationParser.parse("parallel0",
                JsonParser.parseString("""
                        {"bones":{
                          "custom_blade":{"scale":"1-v.hide_weapons"},
                          "custom_shield":{"scale":0}
                        }}
                        """).getAsJsonObject());
        AnimationClip holdSword = BedrockAnimationParser.parse("hold_mainhand:sword",
                JsonParser.parseString("""
                        {"bones":{"custom_blade":{"scale":1}}}
                        """).getAsJsonObject());
        AnimationClip useBow = BedrockAnimationParser.parse("use_mainhand:bow",
                JsonParser.parseString("""
                        {"bones":{"custom_blade":{"scale":1}}}
                        """).getAsJsonObject());
        AnimationClip holdShield = BedrockAnimationParser.parse("hold_offhand$minecraft:shield",
                JsonParser.parseString("""
                        {"bones":{"custom_shield":{"scale":1}}}
                        """).getAsJsonObject());

        Map<String, AnimationClip> clips = new LinkedHashMap<>();
        for (AnimationClip clip : List.of(script, form, holdSword, useBow, holdShield)) {
            clips.put(clip.name(), clip);
        }

        // Simulate CombatMeshCache.bake: DefaultPoseProgram computes visibility and hands it off once.
        DefaultPoseProgram poseProgram = new DefaultPoseProgram(geometry, clips);
        assertEquals(4, poseProgram.hiddenBoneCount());
        CustomHeldItemPolicy fromHandoff = CustomHeldItemPolicy.create(geometry, clips);
        // Second call has no pending handoff and computes visibility from scratch.
        CustomHeldItemPolicy standalone = CustomHeldItemPolicy.create(geometry, clips);

        assertEquals(standalone.selectors(InteractionHand.MAIN_HAND),
                fromHandoff.selectors(InteractionHand.MAIN_HAND));
        assertEquals(Set.of(":sword"), fromHandoff.selectors(InteractionHand.MAIN_HAND));
        assertEquals(standalone.selectors(InteractionHand.OFF_HAND),
                fromHandoff.selectors(InteractionHand.OFF_HAND));
        assertEquals(Set.of("$minecraft:shield"), fromHandoff.selectors(InteractionHand.OFF_HAND));
        assertEquals(standalone.replacementRoots("hold_mainhand:sword"),
                fromHandoff.replacementRoots("hold_mainhand:sword"));
        assertEquals(Set.of("custom_blade"), fromHandoff.replacementRoots("hold_mainhand:sword"));
        assertEquals(standalone.epicItemEffectRoots("use_mainhand:bow"),
                fromHandoff.epicItemEffectRoots("use_mainhand:bow"));
        assertEquals(Set.of("custom_blade"), fromHandoff.epicItemEffectRoots("use_mainhand:bow"));

        // Verify stale handoff rejection if the caller mutates the clip map after DefaultPoseProgram.
        Map<String, AnimationClip> mutableClips = new LinkedHashMap<>(clips);
        new DefaultPoseProgram(geometry, mutableClips);
        mutableClips.remove("parallel0");
        CustomHeldItemPolicy afterMutation = CustomHeldItemPolicy.create(geometry, mutableClips);
        assertEquals(Set.of(), afterMutation.selectors(InteractionHand.MAIN_HAND),
                "Mutating animations after DefaultPoseProgram must invalidate the one-shot handoff");
    }

    @Test
    void cachedCompiledExpressionsAreReusedAcrossDefaultPoseEvaluations() {
        AnimationClip clip = BedrockAnimationParser.parse("pre_parallel.cached",
                JsonParser.parseString("""
                        {
                          "blend_weight":"0.5+0.5",
                          "bones":{"tail":{"scale":["1-v.flag","1-v.flag","1-v.flag"]}}
                        }
                        """).getAsJsonObject());

        ExpressionEngine.Expression firstBlend = clip.blendWeight().compiledExpression();
        assertNotNull(firstBlend);
        assertSame(firstBlend, clip.blendWeight().compiledExpression());

        AnimationClip.VectorValue scaleVal = clip.boneTracks().get("tail").scale().keyframes().get(0).value();
        for (int axis = 0; axis < 3; axis++) {
            ExpressionEngine.Expression compiled = scaleVal.compiledExpression(axis);
            assertNotNull(compiled);
            assertSame(compiled, scaleVal.compiledExpression(axis));
        }
    }

    @Test
    void sharedNonParallelClipCompilationPreservesAutomaticRouletteAndControllerSampling() {
        GeometryDocument geometry = weaponAndShieldRig();
        GeometryDocument.Bone head = bone("head", "Root");
        GeometryDocument.Bone ear = bone("ear", "head");
        ear.pivot(0.0F, 1.0F, 0.0F);
        ear.faces().add(face());
        geometry.add(head);
        geometry.add(ear);
        geometry.linkHierarchy();

        AnimationClip pre = BedrockAnimationParser.parse("pre_parallel0",
                JsonParser.parseString("""
                        {"bones":{"custom_blade":{"scale":0}}}
                        """).getAsJsonObject());
        AnimationClip walk = BedrockAnimationParser.parse("walk",
                JsonParser.parseString("""
                        {"bones":{"ear":{"rotation":[0,0,40]}}}
                        """).getAsJsonObject());
        AnimationClip holdSword = BedrockAnimationParser.parse("hold_mainhand:sword",
                JsonParser.parseString("""
                        {"bones":{"custom_blade":{"scale":1,"rotation":[0,30,0]}}}
                        """).getAsJsonObject());
        AnimationClip extra0 = BedrockAnimationParser.parse("extra0",
                JsonParser.parseString("""
                        {"bones":{"head":{"rotation":[0,0,60]}}}
                        """).getAsJsonObject());

        AnimationController.State idleState = new AnimationController.State(
                "default",
                List.of(
                        new AnimationController.AnimationReference("walk", "v.ctrl_walk"),
                        new AnimationController.AnimationReference("extra0", "v.ctrl_extra")),
                List.of(), List.of(), List.of(),
                new AnimationController.BlendTransition(0.0F, List.of()), false);
        AnimationController controller = new AnimationController(
                "controller.animation.shared_clips", "default", Map.of("default", idleState));

        Map<String, AnimationClip> clips = new LinkedHashMap<>();
        for (AnimationClip clip : List.of(pre, walk, holdSword, extra0)) {
            clips.put(clip.name(), clip);
        }

        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        int headPoseIdx = layout.entries().stream()
                .filter(e -> e.bone().name().equals("head"))
                .findFirst().orElseThrow().auxiliaryIndex();
        int earPoseIdx = layout.entries().stream()
                .filter(e -> e.bone().name().equals("ear"))
                .findFirst().orElseThrow().auxiliaryIndex();

        ParallelAnimationProgram program = new ParallelAnimationProgram(
                "shared_clips_test", geometry, clips, Map.of(controller.name(), controller),
                Map.of(), layout, 1.0F, 1.0F);

        TestEnv env = new TestEnv();
        AnimationControllerProgram.RuntimeState controllerState =
                new AnimationControllerProgram.RuntimeState();

        // 1. Movement-owned evaluation of shared 'walk' clip
        ParallelAnimationProgram.Frame movementFrame = program.sampleMovementAt(
                0.0D, List.of("walk"), "walk", MovementAnimationType.WALK, env, controllerState);
        assertTrue(movementFrame.replaceEpicFightPose());
        Matrix4f expectedEar = new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                .rotateZ((float) Math.toRadians(40.0D)).translate(0.0F, -1.0F, 0.0F);
        assertMatrix(expectedEar, movementFrame.wholeModelDeltas()[earPoseIdx]);

        // 2. Additive automatic evaluation of the same shared 'walk' clip
        ParallelAnimationProgram.Frame automaticFrame = program.sampleAutomaticAt(
                0.0D, List.of("walk"), env);
        assertFalse(automaticFrame.replaceEpicFightPose());
        assertMatrix(expectedEar, automaticFrame.parallelDeltas()[earPoseIdx]);

        // 3. Roulette evaluation of shared 'extra0' clip
        ParallelAnimationProgram.Frame rouletteFrame = program.sampleAt(
                0.0D, "extra0", 0.0D, env);
        Matrix4f expectedHead = new Matrix4f().rotateZ((float) Math.toRadians(60.0D));
        assertMatrix(expectedHead, rouletteFrame.wholeModelDeltas()[headPoseIdx]);
    }

    private static GeometryDocument weaponAndShieldRig() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone root = bone("Root", "");
        GeometryDocument.Bone rightHand = bone("RightHand", "Root");
        GeometryDocument.Bone rightLocator = bone("RightHandLocator", "RightHand");
        GeometryDocument.Bone leftHand = bone("LeftHand", "Root");
        GeometryDocument.Bone leftLocator = bone("LeftHandLocator", "LeftHand");
        GeometryDocument.Bone blade = bone("custom_blade", "RightHand");
        GeometryDocument.Bone bladeMesh = bone("blade_mesh", "custom_blade");
        GeometryDocument.Bone shield = bone("custom_shield", "LeftHand");
        GeometryDocument.Bone shieldMesh = bone("shield_mesh", "custom_shield");
        GeometryDocument.Bone tail = bone("tail", "Root");
        bladeMesh.faces().add(face());
        shieldMesh.faces().add(face());
        tail.faces().add(face());
        for (GeometryDocument.Bone bone : List.of(
                root, rightHand, rightLocator, leftHand, leftLocator,
                blade, bladeMesh, shield, shieldMesh, tail)) {
            geometry.add(bone);
        }
        geometry.linkHierarchy();
        return geometry;
    }

    private static GeometryDocument.Bone bone(String name, String parent) {
        GeometryDocument.Bone bone = new GeometryDocument.Bone(name);
        bone.parentName(parent);
        return bone;
    }

    private static GeometryDocument.Face face() {
        return new GeometryDocument.Face(
                new Vector3f[]{
                        new Vector3f(0.0F, 0.0F, 0.0F),
                        new Vector3f(1.0F, 0.0F, 0.0F),
                        new Vector3f(1.0F, 1.0F, 0.0F),
                        new Vector3f(0.0F, 1.0F, 0.0F)},
                new float[][]{{0.0F, 0.0F}, {1.0F, 0.0F}, {1.0F, 1.0F}, {0.0F, 1.0F}},
                new Vector3f(0.0F, 0.0F, 1.0F));
    }

    private static void assertMatrix(Matrix4f expected, OpenMatrix4f actual) {
        float eps = 1.0E-4F;
        assertEquals(expected.m00(), actual.m00, eps);
        assertEquals(expected.m01(), actual.m01, eps);
        assertEquals(expected.m02(), actual.m02, eps);
        assertEquals(expected.m10(), actual.m10, eps);
        assertEquals(expected.m11(), actual.m11, eps);
        assertEquals(expected.m12(), actual.m12, eps);
        assertEquals(expected.m20(), actual.m20, eps);
        assertEquals(expected.m21(), actual.m21, eps);
        assertEquals(expected.m22(), actual.m22, eps);
        assertEquals(expected.m30(), actual.m30, eps);
        assertEquals(expected.m31(), actual.m31, eps);
        assertEquals(expected.m32(), actual.m32, eps);
    }

    private static final class TestEnv implements ExpressionEngine.Environment {
        private final Map<Integer, Double> vars = new HashMap<>();

        @Override
        public double readVariable(int slot) {
            return vars.getOrDefault(slot, 0.0D);
        }

        @Override
        public boolean hasVariable(int slot) {
            return vars.containsKey(slot);
        }

        @Override
        public void writeVariable(int slot, double value) {
            vars.put(slot, value);
        }

        @Override
        public double readQuery(int slot) {
            return 0.0D;
        }

        @Override
        public double invoke(String name, double[] arguments) {
            return 0.0D;
        }

        @Override
        public double invokeWithText(String name, String[] arguments) {
            return 0.0D;
        }
    }

    private static List<String> methodCalls(String ownerInternalName, String methodName)
            throws IOException {
        List<String> calls = new ArrayList<>();
        try (InputStream in = Phase3BakeAndDeliveryOptimizationTest.class.getClassLoader()
                .getResourceAsStream(ownerInternalName + ".class")) {
            assertNotNull(in, "Missing class resource: " + ownerInternalName);
            new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    if (!methodName.equals(name)) {
                        return null;
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String calledName,
                                                    String calledDesc, boolean isInterface) {
                            calls.add(owner + "#" + calledName);
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        return calls;
    }
}
