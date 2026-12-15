package net.okitsu.ysmepicfightcompat.mesh;

import net.okitsu.ysmepicfightcompat.geometry.GeometryDocument;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import yesman.epicfight.api.animation.Joint;
import yesman.epicfight.api.model.Armature;
import yesman.epicfight.api.utils.math.OpenMatrix4f;
import yesman.epicfight.api.utils.math.Vec3f;
import yesman.epicfight.api.utils.math.Vec4f;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies sheathed and close two-handed weapon alignment across model scales and arm IK. */
class TwoHandGripCouplerTest {
    @Test
    void alignsSheathedBladeAndScabbardAcrossModelScalesWhileKeepingShoulderAndElbowSeams() {
        Armature armature = canonicalBipedArmature();
        OpenMatrix4f[] poses = sheathedKatanaPoses(armature);
        OpenMatrix4f[] snapshot = copy(poses);
        Vector3f expectedDelta = new Vector3f(
                poses[HumanoidRig.RIGHT_TOOL].m30 - poses[HumanoidRig.LEFT_TOOL].m30,
                poses[HumanoidRig.RIGHT_TOOL].m31 - poses[HumanoidRig.LEFT_TOOL].m31,
                poses[HumanoidRig.RIGHT_TOOL].m32 - poses[HumanoidRig.LEFT_TOOL].m32);
        OpenMatrix4f expectedRelative = OpenMatrix4f.mul(
                OpenMatrix4f.invert(poses[HumanoidRig.LEFT_TOOL], null),
                poses[HumanoidRig.RIGHT_TOOL], null);

        for (float[] scale : new float[][]{
                {1.0F, 1.0F, 1.0F},
                {0.85F, 0.85F, 1.0F},
                {0.70F, 0.70F, 1.0F},
                {0.70F, 0.90F, 1.0F},
                {0.85F, 0.85F, 0.75F}}) {
            AuxiliaryBoneLayout layout = segmentedHumanoidLayout(scale[0], scale[1]);
            AuxiliaryPoseMatrices matrices = new AuxiliaryPoseMatrices(layout);
            float meshScale = scale[2];

            OpenMatrix4f[] uncoupled = new ModelPoseRetargeter(layout).retarget(armature, poses);
            assertNotNull(uncoupled);
            Vector3f rightArmSocketBefore = transformPoint(
                    uncoupled[HumanoidRig.RIGHT_ARM], layout.jointPivot(HumanoidRig.RIGHT_ARM));
            Vector3f leftArmSocketBefore = transformPoint(
                    uncoupled[HumanoidRig.LEFT_ARM], layout.jointPivot(HumanoidRig.LEFT_ARM));

            OpenMatrix4f[] complete = matrices.compose(
                    armature, poses, null, null, null, false,
                    null, null, null, null, 0.0F, null, null, meshScale);
            assertNotNull(complete);
            assertEquals(1.0F, matrices.twoHandCouplingWeight(), 1.0E-5F);

            // Shoulder sockets stay pinned to the torso and elbows stay joined.
            int rightArmPose = layout.entryForBoneName("RightArm").poseIndex();
            int rightForearmPose = layout.entryForBoneName("RightForeArm").poseIndex();
            int leftArmPose = layout.entryForBoneName("LeftArm").poseIndex();
            int leftForearmPose = layout.entryForBoneName("LeftForeArm").poseIndex();
            assertVectorNear(rightArmSocketBefore,
                    transformPoint(complete[rightArmPose], layout.jointPivot(HumanoidRig.RIGHT_ARM)),
                    1.0E-4F);
            assertVectorNear(leftArmSocketBefore,
                    transformPoint(complete[leftArmPose], layout.jointPivot(HumanoidRig.LEFT_ARM)),
                    1.0E-4F);
            assertVectorNear(
                    transformPoint(complete[rightArmPose], layout.jointPivot(HumanoidRig.RIGHT_HAND)),
                    transformPoint(complete[rightForearmPose], layout.jointPivot(HumanoidRig.RIGHT_HAND)),
                    1.0E-4F);
            assertVectorNear(
                    transformPoint(complete[leftArmPose], layout.jointPivot(HumanoidRig.LEFT_HAND)),
                    transformPoint(complete[leftForearmPose], layout.jointPivot(HumanoidRig.LEFT_HAND)),
                    1.0E-4F);

            // Non-action displayedAttachmentPoses keeps exact relative blade/scabbard transform.
            OpenMatrix4f[] displayed = matrices.displayedAttachmentPoses(
                    armature, complete, poses, meshScale, false, false);
            assertNotNull(displayed);
            assertVectorNear(expectedDelta, toolDelta(displayed), 1.0E-4F);
            assertMatrixNear(expectedRelative,
                    OpenMatrix4f.mul(OpenMatrix4f.invert(displayed[HumanoidRig.LEFT_TOOL], null),
                            displayed[HumanoidRig.RIGHT_TOOL], null),
                    1.0E-4F);

            // Action-time heldItemAttachmentPoses keeps the exact same blade/scabbard alignment.
            Vector3f rightFist = matrices.displayedFist(complete, HumanoidRig.RIGHT_TOOL);
            Vector3f leftFist = matrices.displayedFist(complete, HumanoidRig.LEFT_TOOL);
            OpenMatrix4f[] actionPoses = matrices.heldItemAttachmentPoses(
                    armature, poses, rightFist, leftFist, null, null, meshScale);
            assertNotNull(actionPoses);
            assertVectorNear(expectedDelta, toolDelta(actionPoses), 1.0E-4F);
            assertMatrixNear(expectedRelative,
                    OpenMatrix4f.mul(OpenMatrix4f.invert(actionPoses[HumanoidRig.LEFT_TOOL], null),
                            actionPoses[HumanoidRig.RIGHT_TOOL], null),
                    1.0E-4F);
        }

        for (int joint = 0; joint < poses.length; joint++) {
            assertMatrixNear(snapshot[joint], poses[joint], 1.0E-6F);
        }
    }

    @Test
    void couplesMidSlideCoaxialSheathingWithoutTriggeringOnIdleOrDualWield() {
        Armature armature = canonicalBipedArmature();
        AuxiliaryBoneLayout layout = segmentedHumanoidLayout(0.75F, 0.75F);
        AuxiliaryPoseMatrices matrices = new AuxiliaryPoseMatrices(layout);

        // Idle / unsheathed wide separation stays uncoupled (weight == 0).
        OpenMatrix4f[] idle = bindPoses(armature);
        OpenMatrix4f[] idleComplete = matrices.compose(
                armature, idle, null, null, null, false, null, null, null);
        assertNotNull(idleComplete);
        assertEquals(0.0F, matrices.twoHandCouplingWeight(), 1.0E-6F);

        // Coaxial mid-slide sheathing (~1.25 m along -Z of Tool_R) couples cleanly.
        OpenMatrix4f[] midSlide = copy(idle);
        midSlide[HumanoidRig.RIGHT_TOOL] = new OpenMatrix4f()
                .translate(0.30F, 1.18F, -0.10F)
                .rotateDeg(40.0F, Vec3f.Y_AXIS);
        OpenMatrix4f scabbardOffset = OpenMatrix4f.mul(
                midSlide[HumanoidRig.RIGHT_TOOL],
                new OpenMatrix4f().translate(0.03F, -0.12F, -1.25F)
                        .rotateDeg(180.0F, Vec3f.X_AXIS),
                null);
        midSlide[HumanoidRig.LEFT_TOOL] = scabbardOffset;

        OpenMatrix4f[] slideComplete = matrices.compose(
                armature, midSlide, null, null, null, false, null, null, null);
        assertNotNull(slideComplete);
        assertEquals(1.0F, matrices.twoHandCouplingWeight(), 1.0E-5F);

        Vector3f rightFist = matrices.displayedFist(slideComplete, HumanoidRig.RIGHT_TOOL);
        Vector3f leftFist = matrices.displayedFist(slideComplete, HumanoidRig.LEFT_TOOL);
        OpenMatrix4f[] actionPoses = matrices.heldItemAttachmentPoses(
                armature, midSlide, rightFist, leftFist, null, null, 1.0F);
        assertNotNull(actionPoses);
        assertVectorNear(toolDelta(midSlide), toolDelta(actionPoses), 1.0E-4F);
    }

    @Test
    void disablesCouplingWhenYsmOwnsFullBodyOrSelectiveHandOrItemSwitch() {
        Armature armature = canonicalBipedArmature();
        OpenMatrix4f[] sheathed = sheathedKatanaPoses(armature);
        AuxiliaryBoneLayout layout = segmentedHumanoidLayout(0.85F, 0.85F);
        AuxiliaryPoseMatrices matrices = new AuxiliaryPoseMatrices(layout);

        matrices.compose(armature, sheathed, null, null, null, true, null, null, null);
        assertEquals(0.0F, matrices.twoHandCouplingWeight(), 1.0E-6F);

        boolean[] replaced = new boolean[layout.entries().size()];
        int rightForearmAux = layout.entryForBoneName("RightForeArm").auxiliaryIndex();
        replaced[rightForearmAux] = true;
        matrices.compose(armature, sheathed, null, null, null, false, replaced, null, null);
        assertEquals(0.0F, matrices.twoHandCouplingWeight(), 1.0E-6F);
        assertTrue(matrices.epicGripWeight(HumanoidRig.RIGHT_TOOL) == 0.0F);
    }

    private static Armature canonicalBipedArmature() {
        Map<String, Joint> table = new LinkedHashMap<>();
        Joint root = joint(table, "Root", HumanoidRig.ROOT, 0.0F, 0.764F, 0.0F);
        Joint thighR = joint(table, "Thigh_R", HumanoidRig.RIGHT_THIGH, 0.12F, 0.0F, 0.0F);
        Joint legR = joint(table, "Leg_R", HumanoidRig.RIGHT_LEG, 0.0F, -0.38F, 0.0F);
        Joint kneeR = joint(table, "Knee_R", HumanoidRig.RIGHT_KNEE, 0.0F, 0.0F, 0.0F);
        Joint thighL = joint(table, "Thigh_L", HumanoidRig.LEFT_THIGH, -0.12F, 0.0F, 0.0F);
        Joint legL = joint(table, "Leg_L", HumanoidRig.LEFT_LEG, 0.0F, -0.38F, 0.0F);
        Joint kneeL = joint(table, "Knee_L", HumanoidRig.LEFT_KNEE, 0.0F, 0.0F, 0.0F);
        Joint torso = joint(table, "Torso", HumanoidRig.TORSO, 0.0F, 0.05F, 0.0F);
        Joint chest = joint(table, "Chest", HumanoidRig.CHEST, 0.0F, 0.30F, 0.0F);
        Joint head = joint(table, "Head", HumanoidRig.HEAD, 0.0F, 0.40F, 0.0F);
        // Canonical Epic Fight clavicle hierarchy: Shoulder on midline, Arm at +/-0.375 m.
        Joint shoulderR = joint(table, "Shoulder_R", HumanoidRig.RIGHT_SHOULDER, 0.0F, 0.40F, 0.0F);
        Joint armR = joint(table, "Arm_R", HumanoidRig.RIGHT_ARM, 0.375F, -0.12F, 0.0F);
        Joint handR = joint(table, "Hand_R", HumanoidRig.RIGHT_HAND, 0.0F, -0.30F, 0.0F);
        Joint toolR = joint(table, "Tool_R", HumanoidRig.RIGHT_TOOL, 0.0F, -0.273F, 0.03F);
        Joint elbowR = joint(table, "Elbow_R", HumanoidRig.RIGHT_ELBOW, 0.0F, -0.30F, 0.0F);
        Joint shoulderL = joint(table, "Shoulder_L", HumanoidRig.LEFT_SHOULDER, 0.0F, 0.40F, 0.0F);
        Joint armL = joint(table, "Arm_L", HumanoidRig.LEFT_ARM, -0.375F, -0.12F, 0.0F);
        Joint handL = joint(table, "Hand_L", HumanoidRig.LEFT_HAND, 0.0F, -0.30F, 0.0F);
        Joint toolL = joint(table, "Tool_L", HumanoidRig.LEFT_TOOL, 0.0F, -0.273F, 0.03F);
        Joint elbowL = joint(table, "Elbow_L", HumanoidRig.LEFT_ELBOW, 0.0F, -0.30F, 0.0F);

        root.addSubJoints(thighR, thighL, torso);
        thighR.addSubJoints(legR);
        legR.addSubJoints(kneeR);
        thighL.addSubJoints(legL);
        legL.addSubJoints(kneeL);
        torso.addSubJoints(chest);
        chest.addSubJoints(head, shoulderR, shoulderL);
        shoulderR.addSubJoints(armR);
        armR.addSubJoints(handR, elbowR);
        handR.addSubJoints(toolR);
        shoulderL.addSubJoints(armL);
        armL.addSubJoints(handL, elbowL);
        handL.addSubJoints(toolL);

        Armature armature = new Armature("biped-sheath-test",
                HumanoidRig.EPIC_JOINT_COUNT, root, table);
        armature.bakeOriginMatrices();
        return armature;
    }

    private static OpenMatrix4f[] sheathedKatanaPoses(Armature armature) {
        Map<Integer, OpenMatrix4f> localOverrides = new LinkedHashMap<>();
        // Rotate Shoulder_R ~55 deg across the chest so Arm_R shifts ~0.40 m toward the left hip,
        // reproducing hold_uchigatana_sheath / Devil Mine Craft Yamato sheathed stance.
        localOverrides.put(HumanoidRig.CHEST, new OpenMatrix4f()
                .translate(0.0F, 0.30F, 0.0F)
                .rotateDeg(-18.0F, Vec3f.Y_AXIS)
                .rotateDeg(12.0F, Vec3f.X_AXIS));
        localOverrides.put(HumanoidRig.RIGHT_SHOULDER, new OpenMatrix4f()
                .translate(0.0F, 0.40F, 0.0F)
                .rotateDeg(54.0F, Vec3f.Y_AXIS)
                .rotateDeg(-22.0F, Vec3f.Z_AXIS));
        localOverrides.put(HumanoidRig.RIGHT_ARM, new OpenMatrix4f()
                .translate(0.375F, -0.12F, 0.0F)
                .rotateDeg(-48.0F, Vec3f.X_AXIS)
                .rotateDeg(32.0F, Vec3f.Z_AXIS));
        localOverrides.put(HumanoidRig.RIGHT_HAND, new OpenMatrix4f()
                .translate(0.0F, -0.30F, 0.0F)
                .rotateDeg(-62.0F, Vec3f.X_AXIS));
        localOverrides.put(HumanoidRig.LEFT_ARM, new OpenMatrix4f()
                .translate(-0.375F, -0.12F, 0.0F)
                .rotateDeg(18.0F, Vec3f.X_AXIS)
                .rotateDeg(-12.0F, Vec3f.Z_AXIS));
        localOverrides.put(HumanoidRig.LEFT_HAND, new OpenMatrix4f()
                .translate(0.0F, -0.30F, 0.0F)
                .rotateDeg(-52.0F, Vec3f.X_AXIS));

        OpenMatrix4f[] poses = AuxiliaryPoseMatrices.allocate(HumanoidRig.EPIC_JOINT_COUNT);
        evaluateHierarchy(armature.rootJoint, new OpenMatrix4f(), localOverrides, poses);
        // Align Tool_L coaxially 0.447 m along -Z of Tool_R with opposed Z axis (sheathed katana).
        poses[HumanoidRig.LEFT_TOOL].load(OpenMatrix4f.mul(
                poses[HumanoidRig.RIGHT_TOOL],
                new OpenMatrix4f().translate(-0.02F, -0.02F, -0.446F)
                        .rotateDeg(180.0F, Vec3f.X_AXIS),
                null));
        return poses;
    }

    private static void evaluateHierarchy(Joint joint, OpenMatrix4f parentWorld,
                                          Map<Integer, OpenMatrix4f> overrides,
                                          OpenMatrix4f[] out) {
        OpenMatrix4f local = overrides.getOrDefault(joint.getId(), joint.getLocalTransform());
        OpenMatrix4f world = OpenMatrix4f.mul(parentWorld, local, null);
        out[joint.getId()].load(world);
        for (Joint child : joint.getSubJoints()) {
            evaluateHierarchy(child, world, overrides, out);
        }
    }

    private static OpenMatrix4f[] bindPoses(Armature armature) {
        OpenMatrix4f[] poses = AuxiliaryPoseMatrices.allocate(HumanoidRig.EPIC_JOINT_COUNT);
        evaluateHierarchy(armature.rootJoint, new OpenMatrix4f(), Map.of(), poses);
        return poses;
    }

    private static AuxiliaryBoneLayout segmentedHumanoidLayout(float horizontalScale,
                                                               float verticalScale) {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone root = bone("Root", null, 0.0F, 0.0F, 0.0F);
        GeometryDocument.Bone waist = bone("Waist", "Root", 0.0F, 0.75F, 0.0F);
        GeometryDocument.Bone chest = bone("UpperBody", "Waist", 0.0F, 1.10F, 0.0F);
        GeometryDocument.Bone head = bone("Head", "UpperBody", 0.0F, 1.50F, 0.0F);
        geometry.add(root);
        geometry.add(waist);
        geometry.add(chest);
        geometry.add(head);

        for (String side : new String[]{"Right", "Left"}) {
            float sx = side.equals("Right") ? 0.32F : -0.32F;
            GeometryDocument.Bone arm = segmentBone(side + "Arm", "UpperBody",
                    sx, 1.38F, 0.0F, 1.08F, 1.38F);
            GeometryDocument.Bone forearm = segmentBone(side + "ForeArm", side + "Arm",
                    sx, 1.08F, 0.0F, 0.81F, 1.08F);
            GeometryDocument.Bone locator = bone(side + "HandLocator", side + "ForeArm",
                    sx, 0.81F, 0.02F);
            geometry.add(arm);
            geometry.add(forearm);
            geometry.add(locator);
        }
        geometry.linkHierarchy();
        return AuxiliaryBoneLayout.create(geometry, horizontalScale, verticalScale);
    }

    private static GeometryDocument.Bone bone(String name, String parent,
                                              float px, float py, float pz) {
        GeometryDocument.Bone bone = new GeometryDocument.Bone(name);
        if (parent != null) {
            bone.parentName(parent);
        }
        bone.pivot(px, py, pz);
        return bone;
    }

    private static GeometryDocument.Bone segmentBone(String name, String parent,
                                                     float px, float py, float pz,
                                                     float minY, float maxY) {
        GeometryDocument.Bone bone = bone(name, parent, px, py, pz);
        Vector3f[] positions = {
                new Vector3f(px - 0.06F, minY, pz),
                new Vector3f(px + 0.06F, minY, pz),
                new Vector3f(px + 0.06F, maxY, pz),
                new Vector3f(px - 0.06F, maxY, pz)
        };
        float[][] uvs = {{0.0F, 0.0F}, {1.0F, 0.0F}, {1.0F, 1.0F}, {0.0F, 1.0F}};
        bone.faces().add(new GeometryDocument.Face(positions, uvs, new Vector3f(0, 0, 1)));
        return bone;
    }

    private static Joint joint(Map<String, Joint> table, String name, int id,
                               float x, float y, float z) {
        Joint joint = new Joint(name, id, new OpenMatrix4f().translate(x, y, z));
        table.put(name, joint);
        return joint;
    }

    private static Vector3f transformPoint(OpenMatrix4f matrix, Vector3f point) {
        Vec4f out = OpenMatrix4f.transform(matrix,
                new Vec4f(point.x(), point.y(), point.z(), 1.0F), new Vec4f());
        return new Vector3f(out.x, out.y, out.z);
    }

    private static Vector3f toolDelta(OpenMatrix4f[] poses) {
        return new Vector3f(
                poses[HumanoidRig.RIGHT_TOOL].m30 - poses[HumanoidRig.LEFT_TOOL].m30,
                poses[HumanoidRig.RIGHT_TOOL].m31 - poses[HumanoidRig.LEFT_TOOL].m31,
                poses[HumanoidRig.RIGHT_TOOL].m32 - poses[HumanoidRig.LEFT_TOOL].m32);
    }

    private static OpenMatrix4f[] copy(OpenMatrix4f[] source) {
        OpenMatrix4f[] result = new OpenMatrix4f[source.length];
        for (int index = 0; index < source.length; index++) {
            result[index] = new OpenMatrix4f(source[index]);
        }
        return result;
    }

    private static void assertVectorNear(Vector3f expected, Vector3f actual, float tolerance) {
        assertEquals(expected.x(), actual.x(), tolerance);
        assertEquals(expected.y(), actual.y(), tolerance);
        assertEquals(expected.z(), actual.z(), tolerance);
    }

    private static void assertMatrixNear(OpenMatrix4f expected, OpenMatrix4f actual,
                                         float tolerance) {
        float[] exp = {expected.m00, expected.m01, expected.m02, expected.m03,
                expected.m10, expected.m11, expected.m12, expected.m13,
                expected.m20, expected.m21, expected.m22, expected.m23,
                expected.m30, expected.m31, expected.m32, expected.m33};
        float[] act = {actual.m00, actual.m01, actual.m02, actual.m03,
                actual.m10, actual.m11, actual.m12, actual.m13,
                actual.m20, actual.m21, actual.m22, actual.m23,
                actual.m30, actual.m31, actual.m32, actual.m33};
        for (int index = 0; index < exp.length; index++) {
            assertEquals(exp[index], act[index], tolerance, "element " + index);
        }
    }
}
