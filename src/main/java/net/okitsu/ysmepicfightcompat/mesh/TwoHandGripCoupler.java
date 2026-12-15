package net.okitsu.ysmepicfightcompat.mesh;

import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import yesman.epicfight.api.animation.Joint;
import yesman.epicfight.api.model.Armature;
import yesman.epicfight.api.utils.math.OpenMatrix4f;
import yesman.epicfight.api.utils.math.Vec4f;

import javax.annotation.Nullable;
import java.util.Arrays;

/**
 * Preserves Epic Fight's relative {@code Tool_R}/{@code Tool_L} offset and keeps both YSM
 * arms connected at their shoulder sockets during sheathed and close two-handed stances.
 *
 * <p>Epic Fight's humanoid armature places {@code Shoulder_R} and {@code Shoulder_L} on the
 * neck midline so clavicle rotation translates {@code Arm_R} ~0.40 m across the chest when a
 * katana or Yamato hilt is held at the opposite hip. Official YSM models bind upper arms
 * directly at their shoulder sockets without a separate clavicle mesh, so retargeting keeps
 * {@code Shoulder} and {@code Arm} co-located to avoid tearing the sleeve from the torso.
 * Without coupling, independent hand placement leaves {@code Tool_R - Tool_L} widened by the
 * suppressed clavicle translation and pulls a rigid blade outside its scabbard.</p>
 */
final class TwoHandGripCoupler {
    private static final int JOINT_COUNT = HumanoidRig.EPIC_JOINT_COUNT;
    private static final float DETERMINANT_EPSILON = 1.0E-10F;
    private static final float VECTOR_EPSILON = 1.0E-6F;
    private static final float SEGMENT_EPSILON = 1.0E-4F;
    private static final float SEAM_TOLERANCE_SQUARED = 1.0E-4F;
    private static final float MIN_CANONICAL_BIND_TOOL_SPAN = 0.25F;
    private static final float CLOSE_GRIP_FULL_RATIO = 0.84F;
    private static final float CLOSE_GRIP_ZERO_RATIO = 0.96F;
    private static final float COAXIAL_MIN_FAR = -1.75F;
    private static final float COAXIAL_FULL_FAR = -1.50F;
    private static final float COAXIAL_FULL_NEAR = -0.20F;
    private static final float COAXIAL_MAX_NEAR = -0.05F;
    private static final float COAXIAL_FULL_RADIAL = 0.30F;
    private static final float COAXIAL_MAX_RADIAL = 0.42F;
    private static final float MAX_REACH_SAFETY = 0.998F;
    private static final float IK_REACH_SAFETY = 0.9995F;
    private static final float CLAVICLE_ANCHOR_BIAS = 0.02F;

    private final AuxiliaryBoneLayout layout;
    private final OpenMatrix4f[] coupledAnchors = AuxiliaryPoseMatrices.allocate(JOINT_COUNT);
    private final int[] parents = new int[JOINT_COUNT];

    private final OpenMatrix4f chestSkinScratch = new OpenMatrix4f();
    private final OpenMatrix4f rightHandSkinScratch = new OpenMatrix4f();
    private final OpenMatrix4f leftHandSkinScratch = new OpenMatrix4f();
    private final OpenMatrix4f upperDeltaMatrix = new OpenMatrix4f();
    private final OpenMatrix4f lowerDeltaMatrix = new OpenMatrix4f();
    private final OpenMatrix4f combinedArmDelta = new OpenMatrix4f();

    private final Quaternionf rightIkHandRotation = new Quaternionf();
    private final Quaternionf leftIkHandRotation = new Quaternionf();
    private final Quaternionf aimRotation = new Quaternionf();
    private final Quaternionf upperSwingRotation = new Quaternionf();
    private final Quaternionf upperRotation = new Quaternionf();
    private final Quaternionf lowerRotation = new Quaternionf();

    private final Vec4f pointScratch = new Vec4f();
    private final Vector3f rightHandToolPoint = new Vector3f();
    private final Vector3f leftHandToolPoint = new Vector3f();
    private final Vector3f rightGripOffset = new Vector3f();
    private final Vector3f leftGripOffset = new Vector3f();
    private final Vector3f epicToolDelta = new Vector3f();
    private final Vector3f coupledFistDelta = new Vector3f();
    private final Vector3f rightChestArmPoint = new Vector3f();
    private final Vector3f leftChestArmPoint = new Vector3f();

    private final Vector3f rightShoulder = new Vector3f();
    private final Vector3f rightElbow = new Vector3f();
    private final Vector3f rightHandElbow = new Vector3f();
    private final Vector3f rightFist0 = new Vector3f();
    private final Vector3f leftShoulder = new Vector3f();
    private final Vector3f leftElbow = new Vector3f();
    private final Vector3f leftHandElbow = new Vector3f();
    private final Vector3f leftFist0 = new Vector3f();

    private final Vector3f preferredLeftFist = new Vector3f();
    private final Vector3f shiftedRightCenter = new Vector3f();
    private final Vector3f coupledLeftFist = new Vector3f();
    private final Vector3f coupledRightFist = new Vector3f();
    private final Vector3f targetRightFist = new Vector3f();
    private final Vector3f targetLeftFist = new Vector3f();

    private final Vector3f ballAxis = new Vector3f();
    private final Vector3f ballUnitAxis = new Vector3f();
    private final Vector3f ballCandidate = new Vector3f();
    private final Vector3f ballCircleCenter = new Vector3f();
    private final Vector3f ballPerp = new Vector3f();
    private final Vector3f ballRef = new Vector3f();

    private final Vector3f ikUpper0 = new Vector3f();
    private final Vector3f ikLower0 = new Vector3f();
    private final Vector3f ikReach0 = new Vector3f();
    private final Vector3f ikReachTarget = new Vector3f();
    private final Vector3f ikUnit0 = new Vector3f();
    private final Vector3f ikUnitNew = new Vector3f();
    private final Vector3f ikCarriedUpper = new Vector3f();
    private final Vector3f ikPerp = new Vector3f();
    private final Vector3f ikPole = new Vector3f();
    private final Vector3f ikFallback = new Vector3f();
    private final Vector3f ikRef = new Vector3f();
    private final Vector3f ikNewElbow = new Vector3f();
    private final Vector3f ikNewElbowRel = new Vector3f();
    private final Vector3f ikCarriedLower = new Vector3f();
    private final Vector3f ikClampedTargetRel = new Vector3f();
    private final Vector3f ikDesiredLower = new Vector3f();
    private final Vector3f ikPivotRotated = new Vector3f();
    private final Vector3f toolDeltaScratch = new Vector3f();

    private Armature preparedArmature;
    private boolean canonicalHumanoidArmature;
    private boolean extendedArmature;
    private float bindToolSpan;
    private float couplingWeight;

    TwoHandGripCoupler(AuxiliaryBoneLayout layout) {
        this.layout = layout;
    }

    void resetState() {
        couplingWeight = 0.0F;
        rightIkHandRotation.identity();
        leftIkHandRotation.identity();
    }

    float couplingWeight() {
        return couplingWeight;
    }

    Quaternionf ikHandRotation(int toolJoint) {
        return toolJoint == HumanoidRig.RIGHT_TOOL ? rightIkHandRotation : leftIkHandRotation;
    }

    void blendTowardUnowned(float unownedSourceWeight) {
        float w = clamp01(unownedSourceWeight);
        if (w <= 0.0F) {
            return;
        }
        couplingWeight *= (1.0F - w);
        Quaternionf identity = aimRotation.identity();
        if (rightIkHandRotation.dot(identity) < 0.0F) {
            rightIkHandRotation.set(-rightIkHandRotation.x, -rightIkHandRotation.y,
                    -rightIkHandRotation.z, -rightIkHandRotation.w);
        }
        rightIkHandRotation.slerp(identity, w).normalize();
        if (leftIkHandRotation.dot(identity) < 0.0F) {
            leftIkHandRotation.set(-leftIkHandRotation.x, -leftIkHandRotation.y,
                    -leftIkHandRotation.z, -leftIkHandRotation.w);
        }
        leftIkHandRotation.slerp(identity, w).normalize();
    }

    boolean isCanonicalHumanoidArmature(@Nullable Armature armature,
                                        Vector3f[] referenceBindOrigins) {
        if (armature == null || armature.getJointNumber() < JOINT_COUNT) {
            return false;
        }
        if (preparedArmature != armature) {
            canonicalHumanoidArmature = inspectArmature(armature, referenceBindOrigins);
            extendedArmature = armature.getJointNumber() > JOINT_COUNT;
            preparedArmature = armature;
        }
        return canonicalHumanoidArmature;
    }

    @Nullable
    OpenMatrix4f[] apply(@Nullable Armature armature,
                         @Nullable OpenMatrix4f[] poses,
                         OpenMatrix4f[] toOrigin,
                         Vector3f[] referenceBindOrigins,
                         @Nullable OpenMatrix4f[] retargetedAnchors,
                         boolean allowCoupling,
                         float gripOwnershipScale,
                         float translationScale) {
        resetState();
        if (!allowCoupling || gripOwnershipScale <= 1.0E-5F
                || poses == null || poses.length < JOINT_COUNT
                || !isCanonicalHumanoidArmature(armature, referenceBindOrigins)) {
            return retargetedAnchors;
        }
        float rawWeight = computeCouplingWeight(poses, bindToolSpan) * clamp01(gripOwnershipScale);
        if (rawWeight <= 1.0E-5F) {
            return retargetedAnchors;
        }
        couplingWeight = rawWeight;
        if (retargetedAnchors == null || retargetedAnchors.length < JOINT_COUNT) {
            return retargetedAnchors;
        }

        Vector3f rightArmBind = layout.jointPivot(HumanoidRig.RIGHT_ARM, extendedArmature);
        Vector3f rightElbowBind = layout.jointPivot(HumanoidRig.RIGHT_HAND, extendedArmature);
        Vector3f rightToolBind = layout.jointPivot(HumanoidRig.RIGHT_TOOL, extendedArmature);
        Vector3f leftArmBind = layout.jointPivot(HumanoidRig.LEFT_ARM, extendedArmature);
        Vector3f leftElbowBind = layout.jointPivot(HumanoidRig.LEFT_HAND, extendedArmature);
        Vector3f leftToolBind = layout.jointPivot(HumanoidRig.LEFT_TOOL, extendedArmature);
        if (rightArmBind == null || rightElbowBind == null || rightToolBind == null
                || leftArmBind == null || leftElbowBind == null || leftToolBind == null) {
            return retargetedAnchors;
        }

        for (int index = 0; index < JOINT_COUNT; index++) {
            if (retargetedAnchors[index] == null || !finite(retargetedAnchors[index])) {
                return retargetedAnchors;
            }
            coupledAnchors[index].load(retargetedAnchors[index]);
        }

        if (!transformPoint(coupledAnchors[HumanoidRig.RIGHT_ARM], rightArmBind, rightShoulder)
                || !transformPoint(coupledAnchors[HumanoidRig.RIGHT_ARM], rightElbowBind, rightElbow)
                || !transformPoint(coupledAnchors[HumanoidRig.RIGHT_HAND], rightElbowBind, rightHandElbow)
                || !transformPoint(coupledAnchors[HumanoidRig.RIGHT_HAND], rightToolBind, rightFist0)
                || !transformPoint(coupledAnchors[HumanoidRig.LEFT_ARM], leftArmBind, leftShoulder)
                || !transformPoint(coupledAnchors[HumanoidRig.LEFT_ARM], leftElbowBind, leftElbow)
                || !transformPoint(coupledAnchors[HumanoidRig.LEFT_HAND], leftElbowBind, leftHandElbow)
                || !transformPoint(coupledAnchors[HumanoidRig.LEFT_HAND], leftToolBind, leftFist0)) {
            return retargetedAnchors;
        }
        if (rightElbow.distanceSquared(rightHandElbow) > SEAM_TOLERANCE_SQUARED
                || leftElbow.distanceSquared(leftHandElbow) > SEAM_TOLERANCE_SQUARED) {
            return retargetedAnchors;
        }

        float rightUpperLen = rightElbow.distance(rightShoulder);
        float rightLowerLen = rightFist0.distance(rightElbow);
        float leftUpperLen = leftElbow.distance(leftShoulder);
        float leftLowerLen = leftFist0.distance(leftElbow);
        if (rightUpperLen < SEGMENT_EPSILON || rightLowerLen < SEGMENT_EPSILON
                || leftUpperLen < SEGMENT_EPSILON || leftLowerLen < SEGMENT_EPSILON) {
            return retargetedAnchors;
        }

        Vector3f refRightToolOrigin = referenceBindOrigins[HumanoidRig.RIGHT_TOOL];
        Vector3f refLeftToolOrigin = referenceBindOrigins[HumanoidRig.LEFT_TOOL];
        Vector3f refRightArmOrigin = referenceBindOrigins[HumanoidRig.RIGHT_ARM];
        Vector3f refLeftArmOrigin = referenceBindOrigins[HumanoidRig.LEFT_ARM];
        if (refRightToolOrigin == null || refLeftToolOrigin == null
                || refRightArmOrigin == null || refLeftArmOrigin == null) {
            return retargetedAnchors;
        }

        rightHandSkinScratch.load(poses[HumanoidRig.RIGHT_HAND])
                .mulBack(toOrigin[HumanoidRig.RIGHT_HAND]);
        leftHandSkinScratch.load(poses[HumanoidRig.LEFT_HAND])
                .mulBack(toOrigin[HumanoidRig.LEFT_HAND]);
        if (!transformPoint(rightHandSkinScratch, refRightToolOrigin, rightHandToolPoint)
                || !transformPoint(leftHandSkinScratch, refLeftToolOrigin, leftHandToolPoint)) {
            return retargetedAnchors;
        }

        OpenMatrix4f rightToolPose = poses[HumanoidRig.RIGHT_TOOL];
        OpenMatrix4f leftToolPose = poses[HumanoidRig.LEFT_TOOL];
        rightGripOffset.set(
                rightToolPose.m30 - rightHandToolPoint.x(),
                rightToolPose.m31 - rightHandToolPoint.y(),
                rightToolPose.m32 - rightHandToolPoint.z());
        leftGripOffset.set(
                leftToolPose.m30 - leftHandToolPoint.x(),
                leftToolPose.m31 - leftHandToolPoint.y(),
                leftToolPose.m32 - leftHandToolPoint.z());
        epicToolDelta.set(
                rightToolPose.m30 - leftToolPose.m30,
                rightToolPose.m31 - leftToolPose.m31,
                rightToolPose.m32 - leftToolPose.m32);

        float safeScale = Float.isFinite(translationScale) && translationScale > 1.0E-7F
                ? translationScale : 1.0F;
        // Solve safeScale * ((F_R - F_L) + (g_R - g_L)) == epicToolDelta for (F_R - F_L)
        // so unscaled 1.0x weapons retain exact blade-to-scabbard spacing on scaled entities too.
        coupledFistDelta.set(epicToolDelta).mul(1.0F / safeScale)
                .sub(rightGripOffset).add(leftGripOffset);

        chestSkinScratch.load(poses[HumanoidRig.CHEST]).mulBack(toOrigin[HumanoidRig.CHEST]);
        float anchorLeftWeight = 0.5F;
        if (transformPoint(chestSkinScratch, refRightArmOrigin, rightChestArmPoint)
                && transformPoint(chestSkinScratch, refLeftArmOrigin, leftChestArmPoint)) {
            OpenMatrix4f rightArmPose = poses[HumanoidRig.RIGHT_ARM];
            OpenMatrix4f leftArmPose = poses[HumanoidRig.LEFT_ARM];
            float rightClavicleShift = distance(rightArmPose.m30, rightArmPose.m31,
                    rightArmPose.m32, rightChestArmPoint);
            float leftClavicleShift = distance(leftArmPose.m30, leftArmPose.m31,
                    leftArmPose.m32, leftChestArmPoint);
            anchorLeftWeight = (rightClavicleShift + CLAVICLE_ANCHOR_BIAS)
                    / (rightClavicleShift + leftClavicleShift + 2.0F * CLAVICLE_ANCHOR_BIAS);
        }

        float rightMaxReach = (rightUpperLen + rightLowerLen) * MAX_REACH_SAFETY;
        float leftMaxReach = (leftUpperLen + leftLowerLen) * MAX_REACH_SAFETY;
        preferredLeftFist.set(rightFist0).sub(coupledFistDelta)
                .lerp(leftFist0, anchorLeftWeight);
        shiftedRightCenter.set(rightShoulder).sub(coupledFistDelta);

        float centerDist = shiftedRightCenter.distance(leftShoulder);
        if (centerDist <= leftMaxReach + rightMaxReach) {
            projectOntoTwoBalls(preferredLeftFist, leftShoulder, leftMaxReach,
                    shiftedRightCenter, rightMaxReach, coupledLeftFist);
            coupledRightFist.set(coupledLeftFist).add(coupledFistDelta);
        } else {
            // Extreme wingspan mid-draw on a very small model: keep the primary hilt arm
            // aimed along the line of action and extend the scabbard arm toward it.
            ballAxis.set(leftShoulder).add(coupledFistDelta).sub(rightShoulder);
            float rightDist = ballAxis.length();
            if (rightDist > VECTOR_EPSILON) {
                coupledRightFist.set(rightShoulder).fma(
                        Math.min(rightMaxReach, rightDist) / rightDist, ballAxis);
            } else {
                coupledRightFist.set(rightFist0);
            }
            ballAxis.set(coupledRightFist).sub(coupledFistDelta).sub(leftShoulder);
            float leftDist = ballAxis.length();
            if (leftDist > VECTOR_EPSILON) {
                coupledLeftFist.set(leftShoulder).fma(
                        Math.min(leftMaxReach, leftDist) / leftDist, ballAxis);
            } else {
                coupledLeftFist.set(leftFist0);
            }
        }

        targetRightFist.set(rightFist0).lerp(coupledRightFist, rawWeight);
        targetLeftFist.set(leftFist0).lerp(coupledLeftFist, rawWeight);

        applyArmIk(coupledAnchors,
                HumanoidRig.RIGHT_SHOULDER, HumanoidRig.RIGHT_ARM,
                HumanoidRig.RIGHT_HAND, HumanoidRig.RIGHT_ELBOW, HumanoidRig.RIGHT_TOOL,
                rightShoulder, rightElbow, rightFist0, targetRightFist,
                rightIkHandRotation);
        applyArmIk(coupledAnchors,
                HumanoidRig.LEFT_SHOULDER, HumanoidRig.LEFT_ARM,
                HumanoidRig.LEFT_HAND, HumanoidRig.LEFT_ELBOW, HumanoidRig.LEFT_TOOL,
                leftShoulder, leftElbow, leftFist0, targetLeftFist,
                leftIkHandRotation);
        return coupledAnchors;
    }

    private void applyArmIk(OpenMatrix4f[] anchors,
                            int shoulderJoint, int armJoint,
                            int handJoint, int elbowJoint, int toolJoint,
                            Vector3f shoulder, Vector3f elbow0,
                            Vector3f fist0, Vector3f targetFist,
                            Quaternionf handRotationOut) {
        OpenMatrix4f armSkin = anchors[armJoint];
        // Default anatomical bend points forward (-Z in the upper-arm basis).
        ikFallback.set(-armSkin.m20, -armSkin.m21, -armSkin.m22);
        if (!solveTwoBoneIk(shoulder, elbow0, fist0, targetFist, ikFallback,
                upperRotation, lowerRotation, ikNewElbow)) {
            handRotationOut.identity();
            return;
        }
        setRotationAboutPoint(shoulder, upperRotation, upperDeltaMatrix);
        setRotationAboutPoint(ikNewElbow, lowerRotation, lowerDeltaMatrix);
        OpenMatrix4f.mul(lowerDeltaMatrix, upperDeltaMatrix, combinedArmDelta);
        if (!finite(upperDeltaMatrix) || !finite(combinedArmDelta)) {
            handRotationOut.identity();
            return;
        }

        anchors[shoulderJoint].mulFront(upperDeltaMatrix);
        anchors[armJoint].mulFront(upperDeltaMatrix);
        anchors[handJoint].mulFront(combinedArmDelta);
        anchors[elbowJoint].mulFront(combinedArmDelta);

        // Shift the model's Tool skin origin with the solved fist without tilting its basis.
        Vector3f toolBind = layout.jointPivot(toolJoint, extendedArmature);
        if (toolBind != null && transformPoint(anchors[handJoint], toolBind, ikClampedTargetRel)) {
            anchors[toolJoint].m30 += ikClampedTargetRel.x() - fist0.x();
            anchors[toolJoint].m31 += ikClampedTargetRel.y() - fist0.y();
            anchors[toolJoint].m32 += ikClampedTargetRel.z() - fist0.z();
        }

        handRotationOut.set(lowerRotation).mul(upperRotation).normalize();
    }

    private boolean solveTwoBoneIk(Vector3f shoulder, Vector3f elbow0,
                                   Vector3f fist0, Vector3f targetFist,
                                   Vector3f fallbackBend,
                                   Quaternionf upperOut, Quaternionf lowerOut,
                                   Vector3f newElbowOut) {
        ikUpper0.set(elbow0).sub(shoulder);
        ikLower0.set(fist0).sub(elbow0);
        ikReach0.set(fist0).sub(shoulder);
        ikReachTarget.set(targetFist).sub(shoulder);

        float len1 = ikUpper0.length();
        float len2 = ikLower0.length();
        float dist0 = ikReach0.length();
        float distTarget = ikReachTarget.length();
        if (len1 < SEGMENT_EPSILON || len2 < SEGMENT_EPSILON
                || dist0 < SEGMENT_EPSILON || distTarget < SEGMENT_EPSILON) {
            return false;
        }

        float minReach = Math.abs(len1 - len2) + SEGMENT_EPSILON;
        float maxReach = (len1 + len2) * IK_REACH_SAFETY;
        if (minReach > maxReach) {
            minReach = maxReach;
        }
        float clampedDist = Math.max(minReach, Math.min(maxReach, distTarget));

        ikUnit0.set(ikReach0).mul(1.0F / dist0);
        ikUnitNew.set(ikReachTarget).mul(1.0F / distTarget);
        setSwingRotation(ikUnit0, ikUnitNew, aimRotation);
        aimRotation.transform(ikUpper0, ikCarriedUpper);

        float proj = ikCarriedUpper.dot(ikUnitNew);
        ikPerp.set(ikCarriedUpper).fma(-proj, ikUnitNew);
        float perpLen = ikPerp.length();
        if (perpLen < SEGMENT_EPSILON) {
            aimRotation.transform(fallbackBend, ikPole);
            ikPerp.set(ikPole).fma(-ikPole.dot(ikUnitNew), ikUnitNew);
            perpLen = ikPerp.length();
            if (perpLen < SEGMENT_EPSILON) {
                ikRef.set(Math.abs(ikUnitNew.z()) < 0.9F ? 0.0F : 1.0F,
                        0.0F,
                        Math.abs(ikUnitNew.z()) < 0.9F ? -1.0F : 0.0F);
                ikUnitNew.cross(ikRef, ikPerp);
                perpLen = ikPerp.length();
                if (perpLen < VECTOR_EPSILON) {
                    return false;
                }
            }
        }
        ikPole.set(ikPerp).mul(1.0F / perpLen);

        float cosAlpha = clamp((len1 * len1 + clampedDist * clampedDist - len2 * len2)
                / (2.0F * len1 * clampedDist), -1.0F, 1.0F);
        float sinAlpha = (float) Math.sqrt(Math.max(0.0F, 1.0F - cosAlpha * cosAlpha));

        ikNewElbowRel.set(ikUnitNew).mul(len1 * cosAlpha).fma(len1 * sinAlpha, ikPole);
        newElbowOut.set(shoulder).add(ikNewElbowRel);

        ikCarriedUpper.normalize();
        ikRef.set(ikNewElbowRel).mul(1.0F / len1);
        setSwingRotation(ikCarriedUpper, ikRef, upperSwingRotation);
        upperOut.set(upperSwingRotation).mul(aimRotation).normalize();

        upperOut.transform(ikLower0, ikCarriedLower);
        float carriedLowerLen = ikCarriedLower.length();
        ikClampedTargetRel.set(shoulder).fma(clampedDist, ikUnitNew);
        ikDesiredLower.set(ikClampedTargetRel).sub(newElbowOut);
        float desiredLowerLen = ikDesiredLower.length();
        if (carriedLowerLen < SEGMENT_EPSILON || desiredLowerLen < SEGMENT_EPSILON) {
            return false;
        }
        ikCarriedLower.mul(1.0F / carriedLowerLen);
        ikDesiredLower.mul(1.0F / desiredLowerLen);
        setSwingRotation(ikCarriedLower, ikDesiredLower, lowerOut);
        return finite(upperOut) && finite(lowerOut);
    }

    /**
     * Enforces the exact coupled {@code Tool_R - Tool_L} offset after individual fist
     * placement so extreme wingspan draw frames and scaled entities never split a blade
     * from its scabbard.
     */
    void coupleToolTranslations(OpenMatrix4f[] originalPoses,
                                OpenMatrix4f rightResult,
                                OpenMatrix4f leftResult,
                                @Nullable Quaternionf displayedFrameRotation,
                                float effectiveWeight) {
        float w = clamp01(effectiveWeight);
        if (w <= 1.0E-5F || originalPoses == null || originalPoses.length < JOINT_COUNT) {
            return;
        }
        OpenMatrix4f origRight = originalPoses[HumanoidRig.RIGHT_TOOL];
        OpenMatrix4f origLeft = originalPoses[HumanoidRig.LEFT_TOOL];
        if (origRight == null || origLeft == null || !finite(origRight) || !finite(origLeft)
                || !finite(rightResult) || !finite(leftResult)) {
            return;
        }
        toolDeltaScratch.set(
                origRight.m30 - origLeft.m30,
                origRight.m31 - origLeft.m31,
                origRight.m32 - origLeft.m32);
        if (displayedFrameRotation != null && finite(displayedFrameRotation)) {
            displayedFrameRotation.transform(toolDeltaScratch);
        }
        float targetLeftX = rightResult.m30 - toolDeltaScratch.x();
        float targetLeftY = rightResult.m31 - toolDeltaScratch.y();
        float targetLeftZ = rightResult.m32 - toolDeltaScratch.z();
        leftResult.m30 += (targetLeftX - leftResult.m30) * w;
        leftResult.m31 += (targetLeftY - leftResult.m31) * w;
        leftResult.m32 += (targetLeftZ - leftResult.m32) * w;
    }

    static float computeCouplingWeight(OpenMatrix4f[] poses, float bindToolSpan) {
        if (poses == null || poses.length < JOINT_COUNT || bindToolSpan < MIN_CANONICAL_BIND_TOOL_SPAN) {
            return 0.0F;
        }
        int[] required = {
                HumanoidRig.CHEST,
                HumanoidRig.RIGHT_ARM, HumanoidRig.RIGHT_HAND, HumanoidRig.RIGHT_TOOL,
                HumanoidRig.LEFT_ARM, HumanoidRig.LEFT_HAND, HumanoidRig.LEFT_TOOL
        };
        for (int joint : required) {
            OpenMatrix4f pose = poses[joint];
            if (pose == null || !finite(pose) || Math.abs(determinant3x3(pose)) <= DETERMINANT_EPSILON) {
                return 0.0F;
            }
        }

        OpenMatrix4f rightTool = poses[HumanoidRig.RIGHT_TOOL];
        OpenMatrix4f leftTool = poses[HumanoidRig.LEFT_TOOL];
        float dx = leftTool.m30 - rightTool.m30;
        float dy = leftTool.m31 - rightTool.m31;
        float dz = leftTool.m32 - rightTool.m32;
        float distSq = dx * dx + dy * dy + dz * dz;
        float dist = (float) Math.sqrt(distSq);

        float closeWeight = 1.0F - smoothstep(
                CLOSE_GRIP_FULL_RATIO * bindToolSpan,
                CLOSE_GRIP_ZERO_RATIO * bindToolSpan,
                dist);

        // Coaxial blade-in-scabbard slide (e.g. sheathing / battojutsu / iaido):
        // Epic Fight swords extend along -Z of Tool_R; while the blade tip slides
        // through the scabbard mouth, Tool_L stays tightly on that -Z line.
        float zx = rightTool.m20;
        float zy = rightTool.m21;
        float zz = rightTool.m22;
        float zLen = (float) Math.sqrt(zx * zx + zy * zy + zz * zz);
        float coaxialWeight = 0.0F;
        if (zLen > VECTOR_EPSILON) {
            float invZ = 1.0F / zLen;
            float axial = dx * (zx * invZ) + dy * (zy * invZ) + dz * (zz * invZ);
            float radial = (float) Math.sqrt(Math.max(0.0F, distSq - axial * axial));
            float axialLow = smoothstep(COAXIAL_MIN_FAR, COAXIAL_FULL_FAR, axial);
            float axialHigh = 1.0F - smoothstep(COAXIAL_FULL_NEAR, COAXIAL_MAX_NEAR, axial);
            float radialWeight = 1.0F - smoothstep(COAXIAL_FULL_RADIAL, COAXIAL_MAX_RADIAL, radial);
            coaxialWeight = axialLow * axialHigh * radialWeight;
        }
        return clamp01(Math.max(closeWeight, coaxialWeight));
    }

    private void projectOntoTwoBalls(Vector3f point,
                                     Vector3f center1, float radius1,
                                     Vector3f center2, float radius2,
                                     Vector3f destination) {
        ballAxis.set(center2).sub(center1);
        float dist = ballAxis.length();
        float d1 = point.distance(center1);
        float d2 = point.distance(center2);
        boolean in1 = d1 <= radius1 + VECTOR_EPSILON;
        boolean in2 = d2 <= radius2 + VECTOR_EPSILON;
        if (in1 && in2) {
            destination.set(point);
            return;
        }
        if (dist <= VECTOR_EPSILON) {
            float r = Math.min(radius1, radius2);
            if (d1 <= r || d1 <= VECTOR_EPSILON) {
                destination.set(point);
            } else {
                destination.set(point).sub(center1).mul(r / d1).add(center1);
            }
            return;
        }
        if (dist >= radius1 + radius2) {
            destination.set(center1).fma(radius1 / dist, ballAxis);
            return;
        }
        if (dist + radius1 <= radius2) {
            if (in1) {
                destination.set(point);
            } else {
                destination.set(point).sub(center1).mul(radius1 / d1).add(center1);
            }
            return;
        }
        if (dist + radius2 <= radius1) {
            if (in2) {
                destination.set(point);
            } else {
                destination.set(point).sub(center2).mul(radius2 / d2).add(center2);
            }
            return;
        }

        if (!in1 && d1 > VECTOR_EPSILON) {
            ballCandidate.set(point).sub(center1).mul(radius1 / d1).add(center1);
            if (ballCandidate.distance(center2) <= radius2 + 1.0E-5F) {
                destination.set(ballCandidate);
                return;
            }
        }
        if (!in2 && d2 > VECTOR_EPSILON) {
            ballCandidate.set(point).sub(center2).mul(radius2 / d2).add(center2);
            if (ballCandidate.distance(center1) <= radius1 + 1.0E-5F) {
                destination.set(ballCandidate);
                return;
            }
        }

        ballUnitAxis.set(ballAxis).mul(1.0F / dist);
        float a = (radius1 * radius1 - radius2 * radius2 + dist * dist) / (2.0F * dist);
        float h = (float) Math.sqrt(Math.max(0.0F, radius1 * radius1 - a * a));
        ballCircleCenter.set(center1).fma(a, ballUnitAxis);
        ballPerp.set(point).sub(ballCircleCenter);
        ballPerp.fma(-ballPerp.dot(ballUnitAxis), ballUnitAxis);
        float perpLen = ballPerp.length();
        if (perpLen <= VECTOR_EPSILON) {
            ballRef.set(0.0F, Math.abs(ballUnitAxis.y()) < 0.9F ? 1.0F : 0.0F,
                    Math.abs(ballUnitAxis.y()) < 0.9F ? 0.0F : 1.0F);
            ballUnitAxis.cross(ballRef, ballPerp);
            perpLen = ballPerp.length();
            if (perpLen <= VECTOR_EPSILON) {
                destination.set(ballCircleCenter);
                return;
            }
        }
        destination.set(ballCircleCenter).fma(h / perpLen, ballPerp);
    }

    private boolean inspectArmature(Armature armature, Vector3f[] referenceBindOrigins) {
        Arrays.fill(parents, Integer.MIN_VALUE);
        if (armature.rootJoint == null || !recordParents(armature.rootJoint, -1)) {
            return false;
        }
        if (parents[HumanoidRig.RIGHT_TOOL] != HumanoidRig.RIGHT_HAND
                || parents[HumanoidRig.RIGHT_HAND] != HumanoidRig.RIGHT_ARM
                || (parents[HumanoidRig.RIGHT_ARM] != HumanoidRig.RIGHT_SHOULDER
                && parents[HumanoidRig.RIGHT_ARM] != HumanoidRig.CHEST)
                || parents[HumanoidRig.LEFT_TOOL] != HumanoidRig.LEFT_HAND
                || parents[HumanoidRig.LEFT_HAND] != HumanoidRig.LEFT_ARM
                || (parents[HumanoidRig.LEFT_ARM] != HumanoidRig.LEFT_SHOULDER
                && parents[HumanoidRig.LEFT_ARM] != HumanoidRig.CHEST)) {
            return false;
        }
        if (!isAncestor(HumanoidRig.CHEST, HumanoidRig.RIGHT_ARM)
                || !isAncestor(HumanoidRig.CHEST, HumanoidRig.LEFT_ARM)) {
            return false;
        }
        Vector3f rightOrigin = referenceBindOrigins[HumanoidRig.RIGHT_TOOL];
        Vector3f leftOrigin = referenceBindOrigins[HumanoidRig.LEFT_TOOL];
        if (rightOrigin == null || leftOrigin == null) {
            return false;
        }
        float span = rightOrigin.distance(leftOrigin);
        if (!Float.isFinite(span) || span < MIN_CANONICAL_BIND_TOOL_SPAN) {
            return false;
        }
        bindToolSpan = span;
        return true;
    }

    private boolean recordParents(Joint joint, int parentId) {
        int id = joint.getId();
        if (id < 0) {
            return false;
        }
        if (id < JOINT_COUNT) {
            if (parents[id] != Integer.MIN_VALUE) {
                return false;
            }
            parents[id] = parentId;
        }
        for (Joint child : joint.getSubJoints()) {
            if (!recordParents(child, id)) {
                return false;
            }
        }
        return true;
    }

    private boolean isAncestor(int ancestor, int joint) {
        int cursor = joint;
        for (int step = 0; step < JOINT_COUNT && cursor >= 0 && cursor < JOINT_COUNT; step++) {
            cursor = parents[cursor];
            if (cursor == ancestor) {
                return true;
            }
        }
        return false;
    }

    private final Matrix4f rotationMatrixScratch = new Matrix4f();

    private void setRotationAboutPoint(Vector3f pivot, Quaternionf rotation,
                                       OpenMatrix4f destination) {
        rotationMatrixScratch.rotation(rotation);
        destination.m00 = rotationMatrixScratch.m00();
        destination.m01 = rotationMatrixScratch.m01();
        destination.m02 = rotationMatrixScratch.m02();
        destination.m03 = 0.0F;
        destination.m10 = rotationMatrixScratch.m10();
        destination.m11 = rotationMatrixScratch.m11();
        destination.m12 = rotationMatrixScratch.m12();
        destination.m13 = 0.0F;
        destination.m20 = rotationMatrixScratch.m20();
        destination.m21 = rotationMatrixScratch.m21();
        destination.m22 = rotationMatrixScratch.m22();
        destination.m23 = 0.0F;
        destination.m33 = 1.0F;
        rotation.transform(pivot, ikPivotRotated);
        destination.m30 = pivot.x() - ikPivotRotated.x();
        destination.m31 = pivot.y() - ikPivotRotated.y();
        destination.m32 = pivot.z() - ikPivotRotated.z();
    }

    private static void setSwingRotation(Vector3f fromUnit, Vector3f toUnit,
                                         Quaternionf destination) {
        float dot = fromUnit.dot(toUnit);
        if (dot > 0.999999F) {
            destination.identity();
            return;
        }
        if (dot < -0.999999F) {
            float ax = fromUnit.y();
            float ay = -fromUnit.x();
            float az = 0.0F;
            float lenSq = ax * ax + ay * ay;
            if (lenSq < 1.0E-6F) {
                ax = 0.0F;
                ay = fromUnit.z();
                az = -fromUnit.y();
                lenSq = ay * ay + az * az;
            }
            float inv = 1.0F / (float) Math.sqrt(lenSq);
            destination.set(ax * inv, ay * inv, az * inv, 0.0F);
            return;
        }
        float cx = fromUnit.y() * toUnit.z() - fromUnit.z() * toUnit.y();
        float cy = fromUnit.z() * toUnit.x() - fromUnit.x() * toUnit.z();
        float cz = fromUnit.x() * toUnit.y() - fromUnit.y() * toUnit.x();
        destination.set(cx, cy, cz, 1.0F + dot).normalize();
    }

    private boolean transformPoint(OpenMatrix4f matrix, Vector3f source, Vector3f destination) {
        pointScratch.set(source.x(), source.y(), source.z(), 1.0F);
        OpenMatrix4f.transform(matrix, pointScratch, pointScratch);
        if (!Float.isFinite(pointScratch.x) || !Float.isFinite(pointScratch.y)
                || !Float.isFinite(pointScratch.z)) {
            return false;
        }
        destination.set(pointScratch.x, pointScratch.y, pointScratch.z);
        return true;
    }

    private static float distance(float x, float y, float z, Vector3f target) {
        float dx = x - target.x();
        float dy = y - target.y();
        float dz = z - target.z();
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static float determinant3x3(OpenMatrix4f matrix) {
        return matrix.m00 * (matrix.m11 * matrix.m22 - matrix.m12 * matrix.m21)
                - matrix.m10 * (matrix.m01 * matrix.m22 - matrix.m02 * matrix.m21)
                + matrix.m20 * (matrix.m01 * matrix.m12 - matrix.m02 * matrix.m11);
    }

    private static float smoothstep(float edge0, float edge1, float value) {
        if (edge0 == edge1) {
            return value < edge0 ? 0.0F : 1.0F;
        }
        float t = clamp01((value - edge0) / (edge1 - edge0));
        return t * t * (3.0F - 2.0F * t);
    }

    private static float clamp01(float value) {
        return clamp(value, 0.0F, 1.0F);
    }

    private static float clamp(float value, float min, float max) {
        return Float.isFinite(value) ? Math.max(min, Math.min(max, value)) : min;
    }

    private static boolean finite(OpenMatrix4f matrix) {
        return Float.isFinite(matrix.m00) && Float.isFinite(matrix.m01)
                && Float.isFinite(matrix.m02) && Float.isFinite(matrix.m03)
                && Float.isFinite(matrix.m10) && Float.isFinite(matrix.m11)
                && Float.isFinite(matrix.m12) && Float.isFinite(matrix.m13)
                && Float.isFinite(matrix.m20) && Float.isFinite(matrix.m21)
                && Float.isFinite(matrix.m22) && Float.isFinite(matrix.m23)
                && Float.isFinite(matrix.m30) && Float.isFinite(matrix.m31)
                && Float.isFinite(matrix.m32) && Float.isFinite(matrix.m33);
    }

    private static boolean finite(Quaternionf value) {
        return Float.isFinite(value.x) && Float.isFinite(value.y)
                && Float.isFinite(value.z) && Float.isFinite(value.w);
    }
}
