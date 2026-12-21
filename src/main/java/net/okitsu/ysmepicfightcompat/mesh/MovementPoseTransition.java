package net.okitsu.ysmepicfightcompat.mesh;

import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.okitsu.ysmepicfightcompat.animation.WeakIdentityKey;
import yesman.epicfight.api.utils.math.OpenMatrix4f;

import javax.annotation.Nullable;
import java.lang.ref.ReferenceQueue;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Smooths YSM pose ownership changes without delaying Epic Fight actions. */
final class MovementPoseTransition {
    static final double DURATION_TICKS = 3.0D;
    private static final double TIME_EPSILON = 1.0E-6D;
    private static final double MAX_UNOBSERVED_TICKS = 20.0D;

    private final Map<WeakIdentityKey<LivingEntity>, EntityChannels> channels = new HashMap<>();
    private final ReferenceQueue<LivingEntity> collectedEntities = new ReferenceQueue<>();

    Set<InteractionHand> apply(
            LivingEntity entity, boolean firstPerson, double animationTicks,
            @Nullable String movementPoseKey, Set<InteractionHand> itemSwitchHands,
            boolean epicFightActionActive,
            AuxiliaryPoseMatrices poses, OpenMatrix4f[] complete) {
        return apply(entity, firstPerson, false, animationTicks, movementPoseKey,
                itemSwitchHands, epicFightActionActive, poses, complete);
    }

    Set<InteractionHand> apply(
            LivingEntity entity, boolean firstPerson, boolean renderingInInventory,
            double animationTicks,
            @Nullable String movementPoseKey, Set<InteractionHand> itemSwitchHands,
            boolean epicFightActionActive,
            AuxiliaryPoseMatrices poses, OpenMatrix4f[] complete) {
        if (entity == null || poses == null || complete == null) {
            return Set.of();
        }
        prune();
        EntityChannels entityChannels = channels.computeIfAbsent(
                new WeakIdentityKey<>(entity, collectedEntities),
                ignored -> new EntityChannels());
        Channel channel = entityChannels.channel(firstPerson, renderingInInventory);
        return channel.apply(animationTicks,
                epicFightActionActive ? null : movementPoseKey,
                itemSwitchHands, epicFightActionActive, poses, complete);
    }

    void releaseEntity(@Nullable LivingEntity entity) {
        prune();
        if (entity != null) {
            channels.remove(new WeakIdentityKey<>(entity, null));
        }
    }

    void clear() {
        channels.clear();
        prune();
    }

    private void prune() {
        for (var collected = collectedEntities.poll(); collected != null;
             collected = collectedEntities.poll()) {
            channels.remove(collected);
        }
    }

    static final class EntityChannels {
        private final Channel firstPerson = new Channel();
        private final Channel thirdPerson = new Channel();
        private final Channel inventory = new Channel();

        Channel channel(boolean firstPerson, boolean renderingInInventory) {
            return firstPerson ? this.firstPerson
                    : renderingInInventory ? inventory : thirdPerson;
        }
    }

    /** Package-visible deterministic state machine for focused matrix tests. */
    static final class Channel {
        @Nullable
        private String previousMovementPoseKey;
        @Nullable
        private OpenMatrix4f[] lastOutput;
        @Nullable
        private OpenMatrix4f[] transitionSource;
        private Set<InteractionHand> previousItemSwitchHands = Set.of();
        private Set<InteractionHand> transitionItemSwitchHands = Set.of();
        private double transitionStart = Double.NaN;
        private double previousAnimationTicks = Double.NaN;
        private float previousRightGrip = 1.0F;
        private float previousLeftGrip = 1.0F;
        private float transitionRightGrip = 1.0F;
        private float transitionLeftGrip = 1.0F;

        void apply(double animationTicks, @Nullable String movementPoseKey,
                   boolean epicFightActionActive,
                   AuxiliaryPoseMatrices poses, OpenMatrix4f[] complete) {
            apply(animationTicks, movementPoseKey, Set.of(),
                    epicFightActionActive, poses, complete);
        }

        Set<InteractionHand> apply(
                double animationTicks, @Nullable String movementPoseKey,
                Set<InteractionHand> itemSwitchHands,
                boolean epicFightActionActive,
                AuxiliaryPoseMatrices poses, OpenMatrix4f[] complete) {
            if (!Double.isFinite(animationTicks) || !valid(complete)) {
                reset();
                return Set.of();
            }
            Set<InteractionHand> currentItemSwitchHands = itemSwitchHands == null
                    ? Set.of() : Set.copyOf(itemSwitchHands);
            if (Double.isFinite(previousAnimationTicks)
                    && (animationTicks + TIME_EPSILON < previousAnimationTicks
                    || animationTicks - previousAnimationTicks > MAX_UNOBSERVED_TICKS)) {
                reset();
            }
            if (lastOutput != null && lastOutput.length != complete.length) {
                reset();
            }

            if (epicFightActionActive) {
                // Hit, guard, dodge, aim and every other Epic Fight action must take
                // over on its first frame, even if an ordinary ownership blend was active.
                transitionSource = null;
                transitionItemSwitchHands = Set.of();
                transitionStart = Double.NaN;
            } else if (!Objects.equals(previousMovementPoseKey, movementPoseKey)) {
                boolean changingWithinYsm = previousMovementPoseKey != null
                        && movementPoseKey != null;
                boolean entryBlendPresent = transitionSource != null
                        && Double.isFinite(transitionStart);
                if (changingWithinYsm && entryBlendPresent) {
                    // Crawl idle/move and ladder up/still/down can alternate every tick.
                    // Keep the original Epic Fight -> YSM ownership blend running while
                    // its live authored target changes; restarting from lastOutput would
                    // pin these states to the initial Epic Fight pose indefinitely.
                    transitionItemSwitchHands = union(
                            transitionItemSwitchHands,
                            union(previousItemSwitchHands, currentItemSwitchHands));
                } else if (lastOutput != null) {
                    // Entering or leaving YSM ownership, or switching between two
                    // authored movements, starts from the exact prior displayed pose.
                    transitionSource = copyOf(lastOutput);
                    transitionRightGrip = previousRightGrip;
                    transitionLeftGrip = previousLeftGrip;
                    transitionItemSwitchHands = union(
                            previousItemSwitchHands, currentItemSwitchHands);
                    transitionStart = animationTicks;
                } else {
                    transitionSource = null;
                    transitionItemSwitchHands = Set.of();
                    transitionStart = Double.NaN;
                }
            }
            previousMovementPoseKey = movementPoseKey;

            Set<InteractionHand> displayedItemSwitchHands = currentItemSwitchHands;
            if (!epicFightActionActive && transitionSource != null) {
                double elapsed = Math.max(0.0D, animationTicks - transitionStart);
                if (elapsed < DURATION_TICKS) {
                    float sourceWeight = (float) (1.0D - elapsed / DURATION_TICKS);
                    poses.blendFromComplete(complete, transitionSource, sourceWeight,
                            transitionRightGrip, transitionLeftGrip);
                    displayedItemSwitchHands = union(
                            displayedItemSwitchHands, transitionItemSwitchHands);
                } else {
                    transitionSource = null;
                    transitionItemSwitchHands = Set.of();
                    transitionStart = Double.NaN;
                }
            }

            OpenMatrix4f[] snapshot = copyOf(complete);
            if (snapshot == null) {
                reset();
                return Set.of();
            }
            lastOutput = snapshot;
            previousRightGrip = poses.epicGripWeight(HumanoidRig.RIGHT_TOOL);
            previousLeftGrip = poses.epicGripWeight(HumanoidRig.LEFT_TOOL);
            previousItemSwitchHands = epicFightActionActive
                    ? Set.of() : currentItemSwitchHands;
            previousAnimationTicks = animationTicks;
            return epicFightActionActive ? Set.of() : displayedItemSwitchHands;
        }

        private void reset() {
            previousMovementPoseKey = null;
            lastOutput = null;
            transitionSource = null;
            previousItemSwitchHands = Set.of();
            transitionItemSwitchHands = Set.of();
            transitionStart = Double.NaN;
            previousAnimationTicks = Double.NaN;
            previousRightGrip = previousLeftGrip = 1.0F;
            transitionRightGrip = transitionLeftGrip = 1.0F;
        }
    }

    private static Set<InteractionHand> union(
            Set<InteractionHand> first, Set<InteractionHand> second) {
        if (first.isEmpty()) {
            return second.isEmpty() ? Set.of() : Set.copyOf(second);
        }
        if (second.isEmpty()) {
            return Set.copyOf(first);
        }
        LinkedHashSet<InteractionHand> result = new LinkedHashSet<>(first);
        result.addAll(second);
        return Set.copyOf(result);
    }

    @Nullable
    private static OpenMatrix4f[] copyOf(OpenMatrix4f[] matrices) {
        if (!valid(matrices)) {
            return null;
        }
        OpenMatrix4f[] copy = new OpenMatrix4f[matrices.length];
        for (int index = 0; index < matrices.length; index++) {
            copy[index] = new OpenMatrix4f(matrices[index]);
        }
        return copy;
    }

    private static boolean valid(@Nullable OpenMatrix4f[] matrices) {
        if (matrices == null || matrices.length == 0) {
            return false;
        }
        for (OpenMatrix4f matrix : matrices) {
            if (matrix == null || !finite(matrix)) {
                return false;
            }
        }
        return true;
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
}
