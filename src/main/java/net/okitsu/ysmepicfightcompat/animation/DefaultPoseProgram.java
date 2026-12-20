package net.okitsu.ysmepicfightcompat.animation;

import net.okitsu.ysmepicfightcompat.geometry.GeometryDocument;
import net.okitsu.ysmepicfightcompat.mesh.HumanoidRig;
import net.okitsu.ysmepicfightcompat.mesh.SkinMeshCompiler;
import yesman.epicfight.api.client.model.MeshPart;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Precomputes the non-animated model form used while Epic Fight owns deformation. */
public final class DefaultPoseProgram {
    private static final double HIDDEN_SCALE = 0.01D;
    private static final int HEALTH = ExpressionEngine.querySlot("query.health");
    private static final int MAX_HEALTH = ExpressionEngine.querySlot("query.max_health");
    private static final int ON_GROUND = ExpressionEngine.querySlot("query.is_on_ground");
    private static final int ALIVE = ExpressionEngine.querySlot("query.is_alive");
    private static final int IDLE = ExpressionEngine.querySlot("ctrl.idle");

    /**
     * One-shot worker-local handoff so {@code CustomHeldItemPolicy.create} reuses the exact
     * visibility map just computed by {@code new DefaultPoseProgram(geometry, animations)}
     * during {@code CombatMeshCache.bake} without evaluating parallel Molang tracks twice.
     */
    private static final ThreadLocal<VisibilityHandoff> RECENT_VISIBILITY = new ThreadLocal<>();

    private record VisibilityHandoff(
            WeakReference<GeometryDocument> geometry,
            WeakReference<Map<String, AnimationClip>> animations,
            int boneCount,
            int clipCount,
            Map<String, Boolean> hiddenByBone) {
    }

    private final Map<String, Boolean> hiddenByBone;
    private final Map<String, Integer> jointByBone;

    public DefaultPoseProgram(GeometryDocument geometry, Map<String, AnimationClip> animations) {
        jointByBone = new HashMap<>(Math.max(16, geometry.bones().size() * 2));
        geometry.bones().values().forEach(bone -> jointByBone.put(bone.name(), HumanoidRig.jointFor(bone)));
        hiddenByBone = calculateVisibility(geometry, animations);
        RECENT_VISIBILITY.set(new VisibilityHandoff(
                new WeakReference<>(geometry),
                new WeakReference<>(animations),
                geometry.bones().size(),
                animations.size(),
                hiddenByBone));
    }

    Map<String, Boolean> hiddenByBone() {
        return hiddenByBone;
    }

    /** Consumes a matching one-shot visibility snapshot from {@code DefaultPoseProgram}, or computes it. */
    static Map<String, Boolean> consumeOrCalculateVisibility(
            GeometryDocument geometry, Map<String, AnimationClip> animations) {
        VisibilityHandoff handoff = RECENT_VISIBILITY.get();
        if (handoff != null) {
            RECENT_VISIBILITY.remove();
            if (handoff.geometry().get() == geometry
                    && handoff.animations().get() == animations
                    && geometry.bones().size() == handoff.boneCount()
                    && animations.size() == handoff.clipCount()) {
                return handoff.hiddenByBone();
            }
        }
        return calculateVisibility(geometry, animations);
    }

    /** Resolve immutable part names once, separately for each converted mesh. */
    public BoundVisibility bind(Set<Map.Entry<String, MeshPart>> parts) {
        List<PartBinding> bindings = new ArrayList<>();
        for (Map.Entry<String, MeshPart> entry : parts) {
            String name = entry.getKey();
            if (!name.startsWith(SkinMeshCompiler.BONE_PART_PREFIX)) {
                continue;
            }
            String bone = name.substring(SkinMeshCompiler.BONE_PART_PREFIX.length());
            bindings.add(new PartBinding(bone, entry.getValue(),
                    hiddenByBone.getOrDefault(bone, false),
                    jointByBone.getOrDefault(bone, HumanoidRig.ROOT)));
        }
        return new BoundVisibility(bindings.toArray(PartBinding[]::new));
    }

    private record PartBinding(String bone, MeshPart part, boolean defaultHidden, int joint) {
    }

    /** Names and joint bindings are fixed; visibility inputs remain live on every draw. */
    public static final class BoundVisibility {
        private final PartBinding[] parts;

        private BoundVisibility(PartBinding[] parts) {
            this.parts = parts;
        }

        public void apply(Map<String, Boolean> firstPersonParts,
                          boolean showUnlistedParts, boolean firstPerson,
                          Set<String> runtimeHiddenBones) {
            for (PartBinding binding : parts) {
                boolean hidden = runtimeHiddenBones == null
                        ? binding.defaultHidden() : runtimeHiddenBones.contains(binding.bone());
                if (firstPerson) {
                    hidden |= !isJointVisible(binding.joint(), firstPersonParts, showUnlistedParts);
                }
                binding.part().setHidden(hidden);
            }
        }
    }

    public int hiddenBoneCount() {
        return (int) hiddenByBone.values().stream().filter(Boolean::booleanValue).count();
    }

    static boolean isJointVisible(int joint, Map<String, Boolean> parts, boolean fallback) {
        return switch (joint) {
            case 1, 2, 3 -> visible(parts, fallback, "rightLeg", "rightPants");
            case 4, 5, 6 -> visible(parts, fallback, "leftLeg", "leftPants");
            case 9 -> visible(parts, fallback, "head", "hat");
            case 10, 11, 12, 13, 14 -> visible(parts, fallback, "rightArm", "rightSleeve");
            case 15, 16, 17, 18, 19 -> visible(parts, fallback, "leftArm", "leftSleeve");
            case 0, 7, 8 -> visible(parts, fallback, "torso", "jacket");
            default -> fallback;
        };
    }

    static Map<String, Boolean> calculateVisibility(
            GeometryDocument geometry, Map<String, AnimationClip> animations) {
        List<AnimationClip> parallel = new ArrayList<>();
        for (AnimationClip clip : animations.values()) {
            if (clip.name().startsWith("pre_parallel") || clip.name().startsWith("parallel")) {
                parallel.add(clip);
            }
        }
        parallel.sort(Comparator.comparing((AnimationClip clip) ->
                        clip.name().startsWith("pre_parallel") ? 0 : 1)
                .thenComparing(AnimationClip::name));

        NeutralEnvironment environment = new NeutralEnvironment();
        Map<String, double[]> directScale = new HashMap<>();
        double[] discardScratch = new double[3];
        for (AnimationClip clip : parallel) {
            for (AnimationClip.TimelineEvent event : clip.timeline()) {
                if (event.time() <= 0.0F) {
                    event.statements().forEach(statement ->
                            ExpressionEngine.compile(statement).evaluate(environment));
                }
            }
            double sampledWeight = sampleScalar(clip.blendWeight(), environment);
            double blendWeight = Double.isFinite(sampledWeight) ? sampledWeight : 1.0D;
            if (Math.abs(blendWeight) <= HIDDEN_SCALE) {
                continue;
            }
            clip.boneTracks().forEach((bone, tracks) -> {
                // YSM models may put variable assignments on non-geometry Molang bones.
                // Evaluate channels in the serialized rotation/position/scale order even
                // when only scale contributes to this precomputed visibility snapshot.
                if (tracks.rotation() != null) {
                    sampleAtZeroInto(tracks.rotation(), environment, discardScratch);
                }
                if (tracks.position() != null) {
                    sampleAtZeroInto(tracks.position(), environment, discardScratch);
                }
                if (tracks.scale() != null) {
                    double[] scale = new double[3];
                    sampleAtZeroInto(tracks.scale(), environment, scale);
                    for (int axis = 0; axis < scale.length; axis++) {
                        scale[axis] = 1.0D + (scale[axis] - 1.0D) * blendWeight;
                        if (!Double.isFinite(scale[axis])) {
                            scale[axis] = 1.0D;
                        }
                    }
                    directScale.put(bone, scale);
                }
            });
        }

        int boneSize = Math.max(16, geometry.bones().size() * 2);
        Map<String, Boolean> result = new HashMap<>(boneSize);
        Map<String, Double> effective = new HashMap<>(boneSize);
        for (GeometryDocument.Bone bone : geometry.bones().values()) {
            result.put(bone.name(), effectiveScale(bone, directScale, effective) < HIDDEN_SCALE);
        }
        return Map.copyOf(result);
    }

    private static void sampleAtZeroInto(AnimationClip.Track track,
                                         ExpressionEngine.Environment environment,
                                         double[] result) {
        List<AnimationClip.Keyframe> keyframes = track.keyframes();
        AnimationClip.Keyframe selected = keyframes.get(0);
        for (int index = 0, size = keyframes.size(); index < size; index++) {
            AnimationClip.Keyframe candidate = keyframes.get(index);
            if (candidate.time() <= 0.0F) {
                selected = candidate;
            }
        }
        AnimationClip.VectorValue value = selected.value();
        for (int axis = 0; axis < 3; axis++) {
            ExpressionEngine.Expression compiled = value.compiledExpression(axis);
            result[axis] = compiled == null
                    ? value.constant(axis)
                    : compiled.evaluate(environment);
        }
    }

    private static double sampleScalar(AnimationClip.ScalarValue value,
                                       ExpressionEngine.Environment environment) {
        ExpressionEngine.Expression compiled = value.compiledExpression();
        return compiled == null ? value.constant() : compiled.evaluate(environment);
    }

    private static double effectiveScale(GeometryDocument.Bone bone,
                                         Map<String, double[]> direct,
                                         Map<String, Double> memo) {
        Double known = memo.get(bone.name());
        if (known != null) {
            return known;
        }
        double[] scale = direct.get(bone.name());
        double own = scale == null ? 1.0D : Math.min(scale[0], Math.min(scale[1], scale[2]));
        double inherited = bone.parent() == null ? 1.0D : effectiveScale(bone.parent(), direct, memo);
        double result = own * inherited;
        memo.put(bone.name(), result);
        return result;
    }

    private static boolean visible(Map<String, Boolean> parts, boolean fallback,
                                   String primary, String overlay) {
        return parts.getOrDefault(primary, fallback) || parts.getOrDefault(overlay, fallback);
    }

    private static final class NeutralEnvironment implements ExpressionEngine.Environment {
        private final Map<Integer, Object> values = new HashMap<>();
        private final Set<Integer> assigned = new HashSet<>();

        @Override
        public double readVariable(int slot) {
            return ExpressionEngine.number(readVariableValue(slot));
        }

        @Override
        public Object readVariableValue(int slot) {
            return values.getOrDefault(slot, 0.0D);
        }

        @Override
        public boolean hasVariable(int slot) {
            return assigned.contains(slot);
        }

        @Override
        public void writeVariable(int slot, double value) {
            writeVariableValue(slot, value);
        }

        @Override
        public void writeVariableValue(int slot, Object value) {
            values.put(slot, ExpressionEngine.boundedValue(value));
            assigned.add(slot);
        }

        @Override
        public double readQuery(int slot) {
            if (slot == HEALTH || slot == MAX_HEALTH) {
                return 20.0D;
            }
            return slot == ON_GROUND || slot == ALIVE || slot == IDLE ? 1.0D : 0.0D;
        }

        @Override
        public Object readQueryValue(int slot) {
            // Conversion has no entity context; preserve ?? for absent references.
            return ExpressionEngine.slotName(slot).equals("ysm.projectile_owner") ? null : readQuery(slot);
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
}
