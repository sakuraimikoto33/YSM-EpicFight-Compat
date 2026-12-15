package net.okitsu.ysmepicfightcompat.render;

import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.UseAnim;
import net.okitsu.ysmepicfightcompat.integration.tlm.TouhouMaidRenderBridge;
import net.okitsu.ysmepicfightcompat.mesh.CompatHumanoidMesh;
import net.okitsu.ysmepicfightcompat.mesh.HumanoidRig;
import org.joml.Vector3f;
import yesman.epicfight.api.utils.math.OpenMatrix4f;
import yesman.epicfight.api.animation.Joint;
import yesman.epicfight.api.model.Armature;
import yesman.epicfight.model.armature.types.ToolHolderArmature;
import yesman.epicfight.world.capabilities.entitypatch.LivingEntityPatch;

import javax.annotation.Nullable;

/** Selects the converted model transform used by Epic Fight's ordinary item renderer. */
public final class HeldItemPoseResolver {
    private static final float YSM_ORIGIN_OFFSET_Y = -1.0F / 16.0F;
    private static final float YSM_ORIGIN_OFFSET_Z = 0.13F - 0.1F;
    // Official YSM's item layer uses T(0, -1/16, -0.1) * Rx(-90), whereas
    // Epic Fight 20.14's standard Tool correction uses T(0, 0, -0.13) * Rx(-90).
    // Convert between those attachment origins before the item-specific transform.
    private static final OpenMatrix4f YSM_ITEM_ORIGIN_ADJUSTMENT = new OpenMatrix4f()
            .translate(0.0F, YSM_ORIGIN_OFFSET_Y, YSM_ORIGIN_OFFSET_Z).unmodifiable();

    private HeldItemPoseResolver() {
    }

    /**
     * Keeps an ordinary item in its physical hand when natural ladder mode is disabled.
     * The patch's persistent hand-parent state is never mutated; only this render lookup
     * is replaced, so Epic Fight still owns all action-time joint changes.
     */
    public static Joint resolveParentJoint(
            LivingEntityPatch<?> patch, InteractionHand hand) {
        if (patch == null || hand == null) {
            return null;
        }
        Joint original = patch.getParentJointOfHand(hand);
        LivingEntity entity = patch.getOriginal();
        if (entity == null) {
            return original;
        }
        if (RenderFrameContext.formHeldItemActive(entity)
                && patch.getArmature() instanceof ToolHolderArmature tools) {
            // This is only a lookup inside one form-owned item draw. Never change
            // the patch's action-time hand-parent state or its gameplay armature.
            return hand == InteractionHand.MAIN_HAND
                    ? tools.rightToolJoint() : tools.leftToolJoint();
        }
        boolean requestedHandHeld =
                RenderFrameContext.keepsLadderItemInHand(entity, hand);
        boolean mainHandHeld = RenderFrameContext.keepsLadderItemInHand(
                entity, InteractionHand.MAIN_HAND);
        if (!usesLadderHandAttachment(hand, requestedHandHeld, mainHandHeld,
                entity.getMainHandItem().getUseAnimation())) {
            return original;
        }
        Armature armature = patch.getArmature();
        if (!(armature instanceof ToolHolderArmature tools)) {
            return original;
        }
        return ladderItemUsesRightTool(hand)
                ? tools.rightToolJoint() : tools.leftToolJoint();
    }

    /**
     * Epic Fight's two-handed bow renderer asks for the OFF_HAND correction while
     * rendering the MAIN_HAND bow. Treat that request as the kept main-hand item;
     * ordinary requests still have to match their own logical hand.
     */
    static boolean usesLadderHandAttachment(
            InteractionHand requestedHand, boolean requestedHandHeld,
            boolean mainHandHeld, UseAnim mainHandUseAnimation) {
        return requestedHandHeld
                || (requestedHand == InteractionHand.OFF_HAND
                && mainHandHeld && mainHandUseAnimation == UseAnim.BOW);
    }

    /** Epic Fight fixes MAIN_HAND to Tool_R and OFF_HAND to Tool_L. */
    static boolean ladderItemUsesRightTool(InteractionHand requestedHand) {
        return requestedHand == InteractionHand.MAIN_HAND;
    }

    /**
     * Resolves the whole correction-matrix expression intercepted in
     * {@code RenderItemBase#getCorrectionMatrix}.
     *
     * <p>A model hand anchor replaces Epic Fight's Tool origin. Its item-layer
     * correction must also be rebased to YSM's post-locator origin; the two renderers
     * use different grip translations. Preserve the live Tool orientation and each
     * item's additional correction, including special weapon poses.</p>
     */
    public static OpenMatrix4f resolveCorrection(
            LivingEntityPatch<?> patch, OpenMatrix4f[] poses,
            OpenMatrix4f itemCorrection, OpenMatrix4f originalPose) {
        int joint = selectedJoint(poses, originalPose);
        if (patch == null || joint < 0) {
            return applyItemCorrection(itemCorrection, originalPose);
        }
        LivingEntity entity = patch.getOriginal();
        CompatHumanoidMesh mesh = RenderFrameContext.currentMeshFor(entity);
        if (mesh == null) {
            return applyItemCorrection(itemCorrection, originalPose);
        }
        int modelToolJoint = RenderFrameContext.hasModelToolAnchor(entity, mesh, joint)
                ? joint : -1;
        float couplingWeight = modelToolJoint == HumanoidRig.LEFT_TOOL
                && RenderFrameContext.hasModelToolAnchor(
                entity, mesh, HumanoidRig.RIGHT_TOOL)
                ? RenderFrameContext.twoHandCouplingWeight(entity, mesh, poses)
                : 0.0F;
        if (AttachmentArmatureScope.isDisplayedPoseArray(patch.getArmature(), poses)) {
            // This skeleton is already placed/scaled, including optional entity
            // scale. Only the separate item-origin convention remains to be applied.
            if (couplingWeight > 0.0F && poses.length > HumanoidRig.RIGHT_TOOL) {
                return applyCoupledYsmAttachmentItemCorrection(
                        itemCorrection, originalPose, poses[HumanoidRig.RIGHT_TOOL],
                        couplingWeight);
            }
            return applyYsmAttachmentItemCorrection(itemCorrection, originalPose, modelToolJoint);
        }
        OpenMatrix4f displayed = RenderFrameContext.displayedAttachmentPose(
                entity, mesh, poses, joint);
        if (displayed != null) {
            if (couplingWeight > 0.0F) {
                OpenMatrix4f rightDisplayed = RenderFrameContext.displayedAttachmentPose(
                        entity, mesh, poses, HumanoidRig.RIGHT_TOOL);
                return applyCoupledYsmAttachmentItemCorrection(
                        itemCorrection, displayed, rightDisplayed, couplingWeight);
            }
            return applyYsmAttachmentItemCorrection(itemCorrection, displayed, modelToolJoint);
        }
        if (joint != HumanoidRig.RIGHT_TOOL && joint != HumanoidRig.LEFT_TOOL) {
            return applyItemCorrection(itemCorrection, originalPose);
        }
        float translationScale = TouhouMaidRenderBridge
                .heldItemTranslationScale(mesh);
        OpenMatrix4f authored = RenderFrameContext.authoredHeldItemPose(
                entity, mesh, poses, joint);
        if (authored != null) {
            return applyYsmAttachmentItemCorrection(itemCorrection,
                    scaleToolTranslation(authored, translationScale), joint);
        }
        Vector3f displayedFist = RenderFrameContext.displayedFist(
                entity, mesh, poses, joint);
        if (displayedFist == null) {
            return applyItemCorrection(itemCorrection,
                    scaleToolTranslation(originalPose, translationScale));
        }
        OpenMatrix4f corrected = mesh.heldItemPose(
                patch.getArmature(), poses, joint, displayedFist);
        if (corrected == null) {
            return applyItemCorrection(itemCorrection,
                    scaleToolTranslation(originalPose, translationScale));
        }
        OpenMatrix4f scaledCorrected = scaleToolTranslation(
                new OpenMatrix4f(corrected), translationScale);
        if (couplingWeight > 0.0F
                && RenderFrameContext.authoredHeldItemPose(
                entity, mesh, poses, HumanoidRig.RIGHT_TOOL) == null) {
            Vector3f rightFist = RenderFrameContext.displayedFist(
                    entity, mesh, poses, HumanoidRig.RIGHT_TOOL);
            OpenMatrix4f rightCorrected = rightFist == null ? null
                    : mesh.heldItemPose(patch.getArmature(), poses,
                    HumanoidRig.RIGHT_TOOL, rightFist);
            if (rightCorrected != null) {
                return applyCoupledYsmAttachmentItemCorrection(
                        itemCorrection, scaledCorrected,
                        scaleToolTranslation(rightCorrected, translationScale),
                        couplingWeight);
            }
        }
        return applyYsmAttachmentItemCorrection(itemCorrection, scaledCorrected, joint);
    }

    static OpenMatrix4f applyItemCorrection(OpenMatrix4f itemCorrection,
                                            OpenMatrix4f toolPose) {
        // Both Epic Fight call sites discard mulFront's return value and later
        // return their reusable transformHolder receiver. Mutate that receiver in
        // both paths. Pose arrays belong to the body and must never be mutated.
        return itemCorrection.mulFront(toolPose);
    }

    static OpenMatrix4f applyYsmAttachmentItemCorrection(
            OpenMatrix4f itemCorrection, OpenMatrix4f attachmentPose, int joint) {
        if (joint == HumanoidRig.RIGHT_TOOL || joint == HumanoidRig.LEFT_TOOL) {
            // P * (YSM_default * inverse(EF_default)) * itemCorrection.
            // Premultiply in the Tool frame: translating after P would leave the
            // offset in world space; replacing itemCorrection would lose overrides.
            itemCorrection.mulFront(YSM_ITEM_ORIGIN_ADJUSTMENT);
        }
        return applyItemCorrection(itemCorrection, attachmentPose);
    }

    /**
     * In sheathed katana poses, {@code Tool_R} and {@code Tool_L} have opposite local
     * Z axes, so independent Tool-local origin translations push the blade and scabbard
     * apart. Sharing {@code Tool_R}'s world-space origin offset preserves Epic Fight's
     * exact relative blade-to-scabbard transform without losing {@code itemCorrection}.
     */
    static OpenMatrix4f applyCoupledYsmAttachmentItemCorrection(
            OpenMatrix4f itemCorrection, OpenMatrix4f leftAttachmentPose,
            @Nullable OpenMatrix4f rightAttachmentPose, float couplingWeight) {
        if (couplingWeight <= 0.0F || rightAttachmentPose == null
                || !Float.isFinite(couplingWeight)) {
            return applyYsmAttachmentItemCorrection(
                    itemCorrection, leftAttachmentPose, HumanoidRig.LEFT_TOOL);
        }
        float weight = Math.max(0.0F, Math.min(1.0F, couplingWeight));
        float leftShiftX = leftAttachmentPose.m10 * YSM_ORIGIN_OFFSET_Y
                + leftAttachmentPose.m20 * YSM_ORIGIN_OFFSET_Z;
        float leftShiftY = leftAttachmentPose.m11 * YSM_ORIGIN_OFFSET_Y
                + leftAttachmentPose.m21 * YSM_ORIGIN_OFFSET_Z;
        float leftShiftZ = leftAttachmentPose.m12 * YSM_ORIGIN_OFFSET_Y
                + leftAttachmentPose.m22 * YSM_ORIGIN_OFFSET_Z;
        float rightShiftX = rightAttachmentPose.m10 * YSM_ORIGIN_OFFSET_Y
                + rightAttachmentPose.m20 * YSM_ORIGIN_OFFSET_Z;
        float rightShiftY = rightAttachmentPose.m11 * YSM_ORIGIN_OFFSET_Y
                + rightAttachmentPose.m21 * YSM_ORIGIN_OFFSET_Z;
        float rightShiftZ = rightAttachmentPose.m12 * YSM_ORIGIN_OFFSET_Y
                + rightAttachmentPose.m22 * YSM_ORIGIN_OFFSET_Z;
        OpenMatrix4f adjusted = new OpenMatrix4f(leftAttachmentPose);
        adjusted.m30 += leftShiftX + (rightShiftX - leftShiftX) * weight;
        adjusted.m31 += leftShiftY + (rightShiftY - leftShiftY) * weight;
        adjusted.m32 += leftShiftZ + (rightShiftZ - leftShiftZ) * weight;
        return applyItemCorrection(itemCorrection, adjusted);
    }

    /**
     * Aligns an Epic Fight item origin with a mesh-local uniform scale without
     * scaling the item basis itself. The source pose is never mutated.
     */
    static OpenMatrix4f scaleToolTranslation(OpenMatrix4f toolPose, float scale) {
        if (toolPose == null || scale == 1.0F) {
            return toolPose;
        }
        OpenMatrix4f adjusted = new OpenMatrix4f(toolPose);
        adjusted.m30 *= scale;
        adjusted.m31 *= scale;
        adjusted.m32 *= scale;
        return adjusted;
    }

    static int selectedJoint(OpenMatrix4f[] poses, OpenMatrix4f selectedPose) {
        if (poses == null || selectedPose == null) {
            return -1;
        }
        int selected = -1;
        for (int joint = 0; joint < poses.length; joint++) {
            if (poses[joint] != selectedPose) {
                continue;
            }
            if (selected >= 0) {
                return -1;
            }
            selected = joint;
        }
        return selected;
    }
}
