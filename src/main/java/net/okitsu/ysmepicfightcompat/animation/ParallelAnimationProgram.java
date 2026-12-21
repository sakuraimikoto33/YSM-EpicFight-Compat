package net.okitsu.ysmepicfightcompat.animation;

import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.item.ItemStack;
import net.okitsu.ysmepicfightcompat.CompatMod;
import net.okitsu.ysmepicfightcompat.config.ClientPreferences;
import net.okitsu.ysmepicfightcompat.geometry.GeometryDocument;
import net.okitsu.ysmepicfightcompat.integration.parcool.EpicParCoolAnimationAccess;
import net.okitsu.ysmepicfightcompat.mesh.AuxiliaryBoneLayout;
import net.okitsu.ysmepicfightcompat.mesh.DisplayedBoneQueries;
import net.okitsu.ysmepicfightcompat.mesh.HumanoidRig;
import net.okitsu.ysmepicfightcompat.network.ClientHeldItemModelPreferences;
import net.okitsu.ysmepicfightcompat.network.ClientMovementAnimationPreferences;
import net.okitsu.ysmepicfightcompat.render.SubEntityRenderPolicy;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import yesman.epicfight.api.utils.math.OpenMatrix4f;

import javax.annotation.Nullable;
import java.lang.ref.ReferenceQueue;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Evaluates YSM auxiliary and whole-model clips without mutating Epic Fight's animator. */
public final class ParallelAnimationProgram {
    private static final float HIDDEN_SCALE = 0.01F;
    private static final float EPSILON = 0.0001F;
    private static final int HEAD_YAW_QUERY = ExpressionEngine.querySlot("ysm.head_yaw");
    private static final int HEAD_PITCH_QUERY = ExpressionEngine.querySlot("ysm.head_pitch");
    private static final Set<Integer> HEAD_YAW_QUERIES = Set.of(
            HEAD_YAW_QUERY,
            ExpressionEngine.querySlot("query.head_x_rotation"),
            ExpressionEngine.querySlot("query.eye_target_y_rotation"));
    private static final Set<Integer> HEAD_PITCH_QUERIES = Set.of(
            HEAD_PITCH_QUERY,
            ExpressionEngine.querySlot("query.head_y_rotation"),
            ExpressionEngine.querySlot("query.eye_target_x_rotation"));
    /** Official YSM controller ending transition: three Minecraft ticks. */
    private static final double FULL_BODY_END_TRANSITION_SECONDS = 3.0D / 20.0D;
    /** Lets a held-item edge survive the controller's initialize-only render frame. */
    private static final double ITEM_SWITCH_CONTROLLER_PENDING_SECONDS = 3.0D / 20.0D;
    /** Matches the complete-matrix ownership blend performed by MovementPoseTransition. */
    private static final double ITEM_SWITCH_EXIT_BLEND_SECONDS = 3.0D / 20.0D;
    private static final Set<String> WHOLE_MODEL_MOUNTED_STATES = Set.of(
            "boat", "ride_pig", "ride", "sit");
    private static final Set<String> MAIN_STATE_CLIP_NAMES = Set.of(
            "idle", "new_idle_empty", "walk", "run", "sneak", "sneaking",
            "jump", "swim", "swim_stand", "climb", "climbing",
            "ladder_up", "ladder_down", "ladder_stillness",
            "fly", "elytra_fly", "crawl", "crawling", "lie",
            "boat", "ride_pig", "ride", "sit",
            "death", "riptide", "sleep", "attacked");
    private static final Set<String> SCRIPT_WORLD_CONTROLLERS = Set.of(
            "player.main", "player.pre_main", "player.post_main",
            "player.hold_mainhand", "player.hold_offhand", "player.pre_hold", "player.post_hold",
            "player.use", "player.pre_use", "player.post_use", "player.swing",
            "player.pre_swing", "player.post_swing", "player.passenger", "player.vehicle",
            "player.armor_head", "player.armor_chest", "player.armor_legs", "player.armor_feet");
    private static final ExecutorService ANIMATION_WORKERS = Executors.newFixedThreadPool(
            Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() - 1)), task -> {
                Thread worker = new Thread(task, "ysm-ef-molang-evaluator");
                worker.setDaemon(true);
                return worker;
            });

    /** Values are reused and remain valid only until the owning entity's next sample. */
    public record Frame(OpenMatrix4f[] parallelDeltas, OpenMatrix4f[] wholeModelDeltas,
                        OpenMatrix4f[] heldItemDeltas,
                        boolean replaceEpicFightPose, boolean customFullBodyPose,
                        boolean[] replaceEpicFightAnchors,
                        boolean[] suppressParallelDeltas,
                        int[] heldItemAnchorJoints,
                        @Nullable OpenMatrix4f[] fullBodyBlendSource,
                        float fullBodyBlendWeight,
                        @Nullable String movementPoseKey,
                        Set<InteractionHand> itemSwitchHands,
                        boolean naturalLadderPose,
                        boolean suppressHeldItemPose,
                        Set<InteractionHand> ladderItemsInHand,
                        Set<String> hiddenBones,
                        @Nullable OpenMatrix4f[] authoredDeltas) {
    }

    /** Discrete inputs only: continuously advancing clip times must not defeat the cap. */
    record EvaluationContext(boolean firstPerson, boolean modelYawAvailable,
                             boolean epicFightActionActive,
                             MovementAnimationType renderedMovement,
                             List<String> clips, String mainClip,
                             MovementAnimationType movement, ModAnimationType modAnimation,
                             OfficialRoamingVariables.RouletteState roulette,
                             Set<InteractionHand> replacementHands,
                             Set<InteractionHand> activeReplacementHands,
                             Set<InteractionHand> itemAnimationHands,
                             boolean movementEnabled, boolean naturalLadder,
                             boolean fastRunToolsOnBack,
                             boolean mainHandEnabled, boolean offHandEnabled,
                             UUID vehicle, boolean ysmVehicle, Object configurationToken) {
        EvaluationContext {
            clips = List.copyOf(clips);
            replacementHands = Set.copyOf(replacementHands);
            activeReplacementHands = Set.copyOf(activeReplacementHands);
            itemAnimationHands = Set.copyOf(itemAnimationHands);
        }
    }

    private record VisibilityBone(GeometryDocument.Bone bone, int parentIndex,
                                  int auxiliaryIndex, boolean authoredPose) {
    }

    private record VisibilityVisit(GeometryDocument.Bone bone, int parentIndex) {
    }

    private record BoneProgram(int visibilityIndex, int auxiliaryIndex,
                               int mirroredVisibilityIndex,
                               int mirroredAuxiliaryIndex,
                               boolean leftArmControl,
                               boolean rightArmControl,
                               boolean epicFightOwned,
                               boolean authoredPose,
                               boolean authoredInfluence,
                               AnimationClip.BoneTracks tracks,
                               CompiledAnimationTrack rotation,
                               CompiledAnimationTrack position,
                               CompiledAnimationTrack scale) {
    }

    /** Epic Fight seam that owns a selectively authored YSM pose subtree. */
    private record HeldAttachment(int anchorJoint, int[] relativePath,
                                  Matrix4f bindRebase) {
        private HeldAttachment {
            relativePath = relativePath.clone();
            bindRebase = new Matrix4f(bindRebase);
        }
    }

    private record ClipProgram(AnimationClip clip, float duration,
                               float itemSwitchDuration,
                               List<BoneProgram> bones, Set<Integer> variableSlots,
                               Set<Integer> querySlots, boolean asyncSafe,
                               boolean authoredHeadPitch, boolean authoredHeadYaw,
                               boolean authoredLeftArmPose,
                               boolean authoredRightArmPose,
                               Set<Integer> replacementIndices,
                               Set<Integer> propReplacementIndices,
                               Map<Integer, HeldAttachment> heldAttachments) {
    }

    private record FullBodyObservation(AutomaticAnimationSelector.ActiveClip active,
                                       InteractionHand hand,
                                       AnimationConditionMatcher.ItemAction action) {
    }

    private record HoldClipSelection(List<AutomaticAnimationSelector.ActiveClip> clips,
                                     Set<String> authoredOnlyClips) { }

    private record FullBodyEnding(AutomaticAnimationSelector.ActiveClip active,
                                  InteractionHand hand, double startedAt, float weight,
                                  @Nullable PoseLayerSnapshot snapshot,
                                  @Nullable FullBodyCompositeSnapshot compositeSnapshot) {
    }

    private record FullBodySwingPlayback(String clipName, InteractionHand hand,
                                         double startedAt, double duration) {
    }

    private record MovementPose(AutomaticAnimationSelector.ActiveClip active,
                                MovementAnimationType movement,
                                ModAnimationType modAnimation) {
        private MovementPose(AutomaticAnimationSelector.ActiveClip active,
                             MovementAnimationType movement) {
            this(active, movement, null);
        }

        private String key() {
            return modAnimation == null ? movement.configKey() + ':' + active.name()
                    : "mod:" + modAnimation.name() + ':' + active.name();
        }
    }

    private record MountedPose(String primaryClip,
                               @Nullable AutomaticAnimationSelector.ActiveClip main) {
        private String key() {
            return "mounted:" + primaryClip;
        }
    }

    private record RoulettePose(ClipProgram program, float localTime,
                                @Nullable AutomaticAnimationSelector.ActiveClip main,
                                long generation) {
        private String key() {
            return "roulette:" + program.clip().name() + ':' + generation;
        }
    }

    /** Resolved movement item display; the ladder arm fallback remains independent. */
    private record MovementItemRenderPolicy(boolean naturalLadderPose,
                                      boolean suppressHeldItemPose,
                                      Set<InteractionHand> itemsInHand,
                                      Set<String> hiddenYsmItemRoots) {
        private static final MovementItemRenderPolicy NONE =
                new MovementItemRenderPolicy(false, false, Set.of(), Set.of());

        private MovementItemRenderPolicy {
            itemsInHand = Set.copyOf(itemsInHand);
            hiddenYsmItemRoots = Set.copyOf(hiddenYsmItemRoots);
        }
    }

    private record ItemSwitchPlayback(double startedAt, double endsAt,
                                      long generation) {
    }

    private record PendingItemSwitch(double observedAt, double expiresAt,
                                     long generation) {
    }

    record ItemSwitchPose(AutomaticAnimationSelector.ActiveClip main,
                          @Nullable MovementAnimationType movement,
                          Set<InteractionHand> hands,
                          Set<InteractionHand> enabledHands,
                          long sequence) {
        ItemSwitchPose {
            hands = Set.copyOf(hands);
            enabledHands = Set.copyOf(enabledHands);
        }

        String key() {
            return "item-switch:" + sequence + ':'
                    + (movement == null ? "stationary" : movement.configKey())
                    + ':' + main.name()
                    + ":active=" + handMask(hands)
                    + ":enabled=" + handMask(enabledHands);
        }

        private static int handMask(Set<InteractionHand> hands) {
            int result = 0;
            if (hands.contains(InteractionHand.MAIN_HAND)) {
                result |= 1;
            }
            if (hands.contains(InteractionHand.OFF_HAND)) {
                result |= 2;
            }
            return result;
        }
    }

    static final class ItemSwitchState {
        private final Map<InteractionHand, ItemSwitchPlayback> playbacks =
                new EnumMap<>(InteractionHand.class);
        private final Map<InteractionHand, PendingItemSwitch> pending =
                new EnumMap<>(InteractionHand.class);
        private final Map<InteractionHand, Double> exitOwnershipUntil =
                new EnumMap<>(InteractionHand.class);
        private Set<String> activeControllerKeys = Set.of();
        private long sequence;

        void reset() {
            playbacks.clear();
            pending.clear();
            exitOwnershipUntil.clear();
            activeControllerKeys = Set.of();
            sequence = 0L;
        }

        private boolean hasPotential(Set<InteractionHand> enabledHands, double now) {
            for (InteractionHand hand : enabledHands) {
                ItemSwitchPlayback playback = playbacks.get(hand);
                PendingItemSwitch edge = pending.get(hand);
                if (playback != null && now <= playback.endsAt() + EPSILON
                        || edge != null && now <= edge.expiresAt() + EPSILON) {
                    return true;
                }
            }
            return false;
        }

        boolean hasPoseOwnershipPotential(
                Set<InteractionHand> enabledHands, double now) {
            for (InteractionHand hand : enabledHands) {
                ItemSwitchPlayback playback = playbacks.get(hand);
                PendingItemSwitch edge = pending.get(hand);
                Double until = exitOwnershipUntil.get(hand);
                if (playback != null && now <= playback.endsAt()
                        + ITEM_SWITCH_EXIT_BLEND_SECONDS + EPSILON
                        || edge != null && now <= edge.expiresAt() + EPSILON
                        || until != null && now <= until + EPSILON) {
                    return true;
                }
            }
            return false;
        }

        boolean needsEvaluation(double now) {
            if (!pending.isEmpty()) {
                return true;
            }
            for (ItemSwitchPlayback playback : playbacks.values()) {
                if (now > playback.endsAt() + EPSILON) {
                    return true;
                }
            }
            for (double until : exitOwnershipUntil.values()) {
                if (now > until + EPSILON) {
                    return true;
                }
            }
            return false;
        }
    }

    static final class FullBodySwingState {
        private FullBodySwingPlayback playback;
        private boolean rawSwingConsumed;
        private boolean endpointPublished;

        void reset() {
            playback = null;
            rawSwingConsumed = false;
            endpointPublished = false;
        }

        boolean needsEvaluation(double now) {
            if (playback == null) {
                return false;
            }
            double elapsed = Math.max(0.0D, now - playback.startedAt());
            return !endpointPublished && elapsed + EPSILON >= playback.duration()
                    || elapsed > playback.duration() + EPSILON;
        }
    }

    private record PoseLayer(int stage, int order,
                             AutomaticAnimationSelector.ActiveClip automatic,
                             AnimationControllerProgram.ActiveAnimation controlled,
                             FullBodyEnding ending) {
    }

    private record AsyncResult(Frame frame, EvaluationScratch scratch) {
    }

    private enum ApplyMode {
        OVERRIDE,
        FULL_BODY,
        PARALLEL
    }

    /** Optional local-space conversion applied after sampling one authored layer. */
    private enum PoseTransform {
        NONE,
        MIRROR_X
    }

    private enum BoneSelection {
        ALL,
        LEFT_ARM_CONTROLS,
        AUTHORED_ONLY;

        private boolean accepts(BoneProgram bone) {
            // Native-only ownership masks writes, never the input evaluation: a
            // suppressed humanoid channel may assign a variable used by a later
            // native channel in this same clip.
            return this != LEFT_ARM_CONTROLS || bone.leftArmControl();
        }
    }

    private static final class ControllerVariableEnvironment
            implements MolangScriptRuntime.Host {
        private final ExpressionEngine.Environment delegate;
        private final Map<Integer, Double> variables;

        private ControllerVariableEnvironment(ExpressionEngine.Environment delegate,
                                              Map<Integer, Double> variables) {
            this.delegate = delegate;
            this.variables = new HashMap<>(variables);
        }

        @Override public MolangScriptRuntime scripts() { return MolangScriptRuntime.scripts(delegate); }
        @Override public boolean externalOutputsEnabled() {
            return MolangScriptRuntime.externalOutputsEnabled(delegate);
        }
        @Override public Object readVariableValue(int slot) {
            return variables.containsKey(slot) ? variables.get(slot) : delegate.readVariableValue(slot);
        }
        @Override public void writeVariableValue(int slot, Object value) {
            if (variables.containsKey(slot)) writeVariable(slot, ExpressionEngine.number(value));
            else delegate.writeVariableValue(slot, value);
        }
        @Override public Object readQueryValue(int slot) {
            MolangScriptRuntime runtime = scripts();
            Object value = runtime == null ? MolangScriptRuntime.UNHANDLED
                    : runtime.read(ExpressionEngine.slotName(slot), this);
            return value == MolangScriptRuntime.UNHANDLED ? delegate.readQueryValue(slot) : value;
        }
        @Override public Object invokeValue(String name, Object[] arguments) {
            MolangScriptRuntime runtime = scripts();
            Object value = runtime == null ? MolangScriptRuntime.UNHANDLED : runtime.invoke(name, arguments, this);
            return value == MolangScriptRuntime.UNHANDLED ? delegate.invokeValue(name, arguments) : value;
        }

        @Override
        public double readVariable(int slot) {
            return variables.containsKey(slot) ? variables.get(slot) : delegate.readVariable(slot);
        }

        @Override
        public boolean hasVariable(int slot) {
            return variables.containsKey(slot) || delegate.hasVariable(slot);
        }

        @Override
        public void writeVariable(int slot, double value) {
            if (variables.containsKey(slot)) {
                variables.put(slot, Double.isFinite(value) ? value : 0.0D);
            } else {
                delegate.writeVariable(slot, value);
            }
        }

        @Override
        public double readQuery(int slot) {
            return delegate.readQuery(slot);
        }

        @Override
        public double invoke(String name, double[] arguments) {
            return delegate.invoke(name, arguments);
        }

        @Override
        public double invokeWithText(String name, String[] arguments) {
            return delegate.invokeWithText(name, arguments);
        }

        @Override
        public double invokeWithMixedArguments(String name, String[] textArguments,
                                               double[] numericArguments) {
            return delegate.invokeWithMixedArguments(name, textArguments, numericArguments);
        }
    }

    /** Native-only sampling keeps expression dataflow without publishing effects. */
    static ExpressionEngine.Environment poseOnlyEnvironment(ExpressionEngine.Environment delegate) {
        return delegate instanceof PoseOnlyEnvironment ? delegate : new PoseOnlyEnvironment(delegate);
    }

    private record PoseOnlyEnvironment(ExpressionEngine.Environment delegate)
            implements MolangScriptRuntime.Host {
        @Override public MolangScriptRuntime scripts() { return MolangScriptRuntime.scripts(delegate); }
        @Override public boolean externalOutputsEnabled() { return false; }
        @Override public boolean hasVariable(int slot) { return delegate.hasVariable(slot); }
        @Override public double readVariable(int slot) { return delegate.readVariable(slot); }
        @Override public Object readVariableValue(int slot) { return delegate.readVariableValue(slot); }
        @Override public void writeVariable(int slot, double value) { delegate.writeVariable(slot, value); }
        @Override public void writeVariableValue(int slot, Object value) { delegate.writeVariableValue(slot, value); }
        @Override public Object[] arguments() { return delegate.arguments(); }
        @Override public double readQuery(int slot) { return ExpressionEngine.number(readQueryValue(slot)); }
        @Override public Object readQueryValue(int slot) {
            MolangScriptRuntime runtime = scripts();
            Object value = runtime == null ? MolangScriptRuntime.UNHANDLED
                    : runtime.read(ExpressionEngine.slotName(slot), this);
            return value == MolangScriptRuntime.UNHANDLED ? delegate.readQueryValue(slot) : value;
        }
        @Override public Object invokeValue(String name, Object[] arguments) {
            if (externalOutput(name)) return 0.0D;
            MolangScriptRuntime runtime = scripts();
            Object value = runtime == null ? MolangScriptRuntime.UNHANDLED
                    : runtime.invoke(name, arguments, this);
            return value == MolangScriptRuntime.UNHANDLED ? delegate.invokeValue(name, arguments) : value;
        }
        @Override public double invoke(String name, double[] arguments) {
            return externalOutput(name) ? 0.0D : delegate.invoke(name, arguments);
        }
        @Override public double invokeWithText(String name, String[] arguments) {
            return externalOutput(name) ? 0.0D : delegate.invokeWithText(name, arguments);
        }
        @Override public double invokeWithMixedArguments(String name, String[] text, double[] numeric) {
            return externalOutput(name) ? 0.0D : delegate.invokeWithMixedArguments(name, text, numeric);
        }
        private static boolean externalOutput(String name) {
            return switch (normalize(name)) {
                case "ysm.play_sound", "ysm.stop_sound", "ysm.stop_all_sounds",
                     "ysm.particle", "ysm.abs_particle", "ysm.sync" -> true;
                default -> false;
            };
        }
    }

    private static final class PoseScratch {
        private final float[][] positions;
        private final float[][] rotations;
        private final float[][] scales;
        private final boolean[] hasPosition;
        private final boolean[] hasRotation;
        private final boolean[] hasScale;
        private final Matrix4f[] localAnimated;
        private final Matrix4f[] deltaModel;
        private final Matrix4f[] chainDelta;
        private final OpenMatrix4f[] output;

        private PoseScratch(int count) {
            positions = new float[count][3];
            rotations = new float[count][3];
            scales = new float[count][3];
            hasPosition = new boolean[count];
            hasRotation = new boolean[count];
            hasScale = new boolean[count];
            localAnimated = matrices(count);
            deltaModel = matrices(count);
            chainDelta = matrices(count);
            output = openMatrices(count);
        }

        private void reset() {
            Arrays.fill(hasPosition, false);
            Arrays.fill(hasRotation, false);
            Arrays.fill(hasScale, false);
            for (float[] position : positions) {
                Arrays.fill(position, 0.0F);
            }
            for (float[] rotation : rotations) {
                Arrays.fill(rotation, 0.0F);
            }
            for (float[] scale : scales) {
                Arrays.fill(scale, 1.0F);
            }
        }
    }

    private final AuxiliaryBoneLayout layout;
    private final Set<GeometryDocument.Bone> epicFightPoseControls;
    private final String modelId;
    private final List<VisibilityBone> visibilityBones;
    private final List<ClipProgram> parallelClips;
    private final Map<String, ClipProgram> automaticClips;
    private final Map<String, ClipProgram> controllerClips;
    private final Map<String, ClipProgram> rouletteClips;
    private final Map<String, ClipProgram> scriptClips;
    private final Map<String, String> scriptSources;
    private final Map<String, MolangScriptRuntime.Clip> scriptClipInfo;
    private final AutomaticAnimationSelector automaticSelector;
    private final CustomHeldItemPolicy customHeldItems;
    private final AnimationControllerProgram controllerProgram;
    private final Map<String, Set<InteractionHand>> heldItemControllerHands;
    private final boolean authoredSwingControllerSound;
    private final boolean hasVehicleController;
    private final float horizontalScale;
    private final float verticalScale;
    private final Map<WeakIdentityKey<LivingEntity>, RenderContextState<RuntimeState>> states =
            new HashMap<>();
    private final ReferenceQueue<LivingEntity> collectedStateEntities = new ReferenceQueue<>();

    private final int auxiliaryCount;
    private final int headAuxiliaryIndex;
    private final Set<Integer> headControlAuxiliaryIndices;
    private final EvaluationScratch testScratch;

    public ParallelAnimationProgram(GeometryDocument geometry,
                                    Map<String, AnimationClip> animations,
                                    AuxiliaryBoneLayout layout,
                                    float horizontalScale, float verticalScale) {
        this("", geometry, animations, Map.of(), layout, horizontalScale, verticalScale);
    }

    public ParallelAnimationProgram(GeometryDocument geometry,
                                    Map<String, AnimationClip> animations,
                                    Map<String, AnimationController> controllers,
                                    AuxiliaryBoneLayout layout,
                                    float horizontalScale, float verticalScale) {
        this("", geometry, animations, controllers, layout, horizontalScale, verticalScale);
    }

    public ParallelAnimationProgram(String modelId, GeometryDocument geometry,
                                    Map<String, AnimationClip> animations,
                                    Map<String, AnimationController> controllers,
                                    AuxiliaryBoneLayout layout,
                                    float horizontalScale, float verticalScale) {
        this(modelId, geometry, animations, controllers, Map.of(), layout,
                horizontalScale, verticalScale);
    }

    public ParallelAnimationProgram(String modelId, GeometryDocument geometry,
                                    Map<String, AnimationClip> animations,
                                    Map<String, AnimationController> controllers,
                                    Map<String, String> functions,
                                    AuxiliaryBoneLayout layout,
                                    float horizontalScale, float verticalScale) {
        this.modelId = modelId == null ? "" : modelId;
        scriptSources = Map.copyOf(functions);
        this.layout = layout;
        this.epicFightPoseControls = epicFightPoseControls(layout);
        this.horizontalScale = positiveScale(horizontalScale);
        this.verticalScale = positiveScale(verticalScale);
        auxiliaryCount = layout.entries().size();
        AuxiliaryBoneLayout.Entry head = primaryHeadControl(layout);
        headAuxiliaryIndex = head == null ? -1 : head.auxiliaryIndex();
        headControlAuxiliaryIndices = headControlAuxiliaryIndices(layout, head);
        visibilityBones = visibilityBones(geometry, layout);
        Map<String, Integer> visibilityByName = new HashMap<>();
        for (int index = 0; index < visibilityBones.size(); index++) {
            visibilityByName.putIfAbsent(normalize(visibilityBones.get(index).bone().name()), index);
        }
        parallelClips = compileParallelClips(animations, visibilityByName);
        customHeldItems = CustomHeldItemPolicy.create(geometry, animations);
        Map<String, ClipProgram> nonParallelBaseClips =
                compileBaseNonParallelClips(animations, visibilityByName);
        automaticClips = compileAutomaticClips(nonParallelBaseClips);
        controllerClips = compileControllerClips(nonParallelBaseClips);
        rouletteClips = compileRouletteClips(nonParallelBaseClips);
        Map<String, ClipProgram> scripted = new HashMap<>();
        Map<String, MolangScriptRuntime.Clip> scriptInfo = new HashMap<>();
        if (!scriptSources.isEmpty()) {
            scripted.putAll(controllerClips);
            parallelClips.forEach(program -> scripted.putIfAbsent(normalize(program.clip().name()), program));
            animations.forEach((name, clip) -> scriptInfo.put(normalize(name),
                    new MolangScriptRuntime.Clip(duration(clip), clip.playback())));
        }
        scriptClips = Map.copyOf(scripted);
        scriptClipInfo = Map.copyOf(scriptInfo);
        Map<String, AutomaticAnimationSelector.ClipInfo> automaticInfo = new HashMap<>();
        automaticClips.forEach((name, program) -> automaticInfo.put(name,
                new AutomaticAnimationSelector.ClipInfo(program.duration())));
        automaticSelector = new AutomaticAnimationSelector(automaticInfo);
        Map<String, AnimationControllerProgram.ClipInfo> controllerInfo = new HashMap<>();
        animations.values().forEach(clip -> {
            String name = normalize(clip.name());
            controllerInfo.putIfAbsent(name, new AnimationControllerProgram.ClipInfo(
                    duration(clip), clip.playback(),
                    controllerClips.containsKey(name)));
        });
        heldItemControllerHands = customHeldItemControllerHands(controllers);
        LinkedHashSet<String> heldItemControllers = new LinkedHashSet<>(
                heldItemControllerHands.keySet());
        if (controllers != null) {
            controllers.keySet().stream()
                    .map(ParallelAnimationProgram::normalize)
                    .filter(name -> !holdControllerHands(name).isEmpty())
                    .forEach(heldItemControllers::add);
        }
        hasVehicleController = controllers != null && controllers.keySet().stream()
                .map(ParallelAnimationProgram::normalize)
                .anyMatch(name -> slot(name, "vehicle"));
        authoredSwingControllerSound = authoredSwingControllerSound(
                controllers, heldItemControllers, animations);
        controllerProgram = new AnimationControllerProgram(
                controllers, controllerInfo, heldItemControllers);

        testScratch = new EvaluationScratch(visibilityBones.size(), auxiliaryCount,
                layout.rigBindings().hasAuthoredBranches());
    }

    private static Set<Integer> headControlAuxiliaryIndices(
            AuxiliaryBoneLayout layout, @Nullable AuxiliaryBoneLayout.Entry head) {
        if (head == null) {
            return Set.of();
        }
        LinkedHashSet<Integer> result = new LinkedHashSet<>();
        int auxiliary = head.auxiliaryIndex();
        while (auxiliary >= 0 && auxiliary < layout.entries().size()) {
            AuxiliaryBoneLayout.Entry entry = layout.entries().get(auxiliary);
            if (!isHeadControlName(entry.bone().name()) || !result.add(auxiliary)) {
                break;
            }
            auxiliary = entry.parentAuxiliaryIndex();
        }
        return Set.copyOf(result);
    }

    @Nullable
    private static AuxiliaryBoneLayout.Entry primaryHeadControl(
            AuxiliaryBoneLayout layout) {
        AuxiliaryBoneLayout.Entry exact = layout.entryForBoneName("Head");
        if (exact != null && !layout.rigBindings().usesAuthoredPose(exact.bone())) {
            return exact;
        }
        for (AuxiliaryBoneLayout.Entry entry : layout.entries()) {
            if (!layout.rigBindings().usesAuthoredPose(entry.bone())
                    && "head".equals(canonicalControlName(entry.bone().name()))) {
                return entry;
            }
        }
        exact = layout.entryForBoneName("AllHead");
        if (exact != null && !layout.rigBindings().usesAuthoredPose(exact.bone())) {
            return exact;
        }
        for (AuxiliaryBoneLayout.Entry entry : layout.entries()) {
            if (!layout.rigBindings().usesAuthoredPose(entry.bone())
                    && "allhead".equals(canonicalControlName(entry.bone().name()))) {
                return entry;
            }
        }
        return null;
    }

    private static boolean isHeadControlName(String name) {
        String canonical = canonicalControlName(name);
        return canonical.equals("head") || canonical.equals("mhead")
                || canonical.equals("allhead");
    }

    private static String canonicalControlName(String name) {
        String compact = name == null ? "" : name.toLowerCase(Locale.ROOT)
                .replace("_", "").replace(" ", "");
        String previous;
        do {
            previous = compact;
            int end = compact.length();
            while (end > 0 && Character.isDigit(compact.charAt(end - 1))) {
                end--;
            }
            compact = compact.substring(0, end);
            if (compact.endsWith("default")) {
                compact = compact.substring(
                        0, compact.length() - "default".length());
            }
        } while (!compact.equals(previous));
        return compact;
    }

    private Map<String, Set<InteractionHand>> customHeldItemControllerHands(
            Map<String, AnimationController> controllers) {
        if (controllers == null || controllers.isEmpty()) {
            return Map.of();
        }
        EnumMap<InteractionHand, Set<Integer>> indicesByHand =
                new EnumMap<>(InteractionHand.class);
        for (InteractionHand hand : InteractionHand.values()) {
            LinkedHashSet<Integer> indices = new LinkedHashSet<>();
            for (String root : customHeldItems.allReplacementRoots(hand)) {
                AuxiliaryBoneLayout.Entry entry = layout.entryForBoneName(root);
                if (entry != null) {
                    indices.add(entry.auxiliaryIndex());
                }
            }
            indicesByHand.put(hand, Set.copyOf(indices));
        }
        Map<String, Set<InteractionHand>> result = new LinkedHashMap<>();
        controllers.forEach((name, controller) -> {
            LinkedHashSet<Integer> affected = new LinkedHashSet<>();
            controller.states().values().stream()
                    .filter(state -> !state.name().equals("ysm-builtin"))
                    .flatMap(state -> state.animations().stream())
                    .map(reference -> controllerClips.get(normalize(reference.name())))
                    .filter(Objects::nonNull)
                    .forEach(program -> affected.addAll(program.replacementIndices()));
            LinkedHashSet<InteractionHand> hands = new LinkedHashSet<>();
            indicesByHand.forEach((hand, indices) -> {
                if (indices.stream().anyMatch(affected::contains)) {
                    hands.add(hand);
                }
            });
            if (!hands.isEmpty()) {
                result.put(normalize(name), Set.copyOf(hands));
            }
        });
        return Map.copyOf(result);
    }

    static boolean authoredSwingControllerSound(
            Map<String, AnimationController> controllers,
            Set<String> allowedControllers,
            Map<String, AnimationClip> animations) {
        if (controllers == null || controllers.isEmpty()
                || allowedControllers == null || allowedControllers.isEmpty()) {
            return false;
        }
        Map<String, AnimationClip> normalizedAnimations = new HashMap<>();
        if (animations != null) {
            animations.forEach((name, clip) -> {
                if (clip != null) {
                    normalizedAnimations.putIfAbsent(normalize(name), clip);
                    normalizedAnimations.putIfAbsent(normalize(clip.name()), clip);
                }
            });
        }
        for (Map.Entry<String, AnimationController> entry : controllers.entrySet()) {
            String name = normalize(entry.getKey());
            AnimationController controller = entry.getValue();
            if (controller == null || !allowedControllers.contains(name)
                    || !name.contains("swing")) {
                continue;
            }
            for (AnimationController.State state : controller.states().values()) {
                if (!state.soundEffects().isEmpty()
                        || containsPlaySound(state.onEntry())
                        || containsPlaySound(state.onExit())) {
                    return true;
                }
                for (AnimationController.AnimationReference reference
                        : state.name().equals("ysm-builtin") ? List.<AnimationController.AnimationReference>of()
                        : state.animations()) {
                    if (hasSoundOutput(normalizedAnimations.get(
                            normalize(reference.name())))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean containsPlaySound(List<String> statements) {
        return statements != null && statements.stream()
                .filter(statement -> statement != null)
                .map(statement -> statement.toLowerCase(Locale.ROOT))
                .anyMatch(statement -> statement.contains("ysm.play_sound"));
    }

    public boolean isEmpty() {
        return parallelClips.isEmpty() && automaticClips.isEmpty()
                && controllerProgram.isEmpty() && rouletteClips.isEmpty() && scriptSources.isEmpty();
    }

    /** Whether this model replaces Epic Fight's item rendering for the current hand item. */
    public boolean replacesHeldItem(LivingEntity entity, InteractionHand hand) {
        return ClientHeldItemModelPreferences.usesYsm(entity, modelId, hand)
                && customHeldItems.replaces(entity, hand);
    }

    /** Model-authored HOLD geometry without consulting the current display setting. */
    public boolean authorsHeldItem(LivingEntity entity, ItemStack stack) {
        return customHeldItems.authorsHeldItemAtRest(entity, stack);
    }

    /** Item-definition lookup used by server sound notifications before render catches up. */
    public boolean replacesAttackItem(LivingEntity entity, InteractionHand hand) {
        return ClientHeldItemModelPreferences.usesYsm(entity, modelId, hand)
                && customHeldItems.replacesAttackItem(entity, hand);
    }

    /** Whether the current replacement attack has an authored sound route. */
    public boolean hasAttackSoundRoute(LivingEntity entity, InteractionHand hand) {
        if (!replacesAttackItem(entity, hand)) {
            return false;
        }
        RuntimeState state = stateFor(entity, false);
        if (state != null && state.attackSoundRouteHands.contains(hand)) {
            return true;
        }
        for (Map.Entry<String, ClipProgram> entry : automaticClips.entrySet()) {
            String name = entry.getKey();
            if (customHeldItems.replacementHand(name) == hand
                    && customHeldItems.clipAction(name)
                    == AnimationConditionMatcher.ItemAction.SWING
                    && customHeldItems.matchesClipItem(entity, name)
                    && (hasSoundOutput(entry.getValue())
                    || authoredSwingControllerSound)) {
                return true;
            }
        }
        return false;
    }

    /** Advances outputs for a ready model that was not sampled by rendering this tick. */
    public void advanceOutputs(LivingEntity entity, boolean firstPerson) {
        advanceOutputs(entity, firstPerson, true);
    }

    /** Advances outputs while respecting the current Epic Fight pose owner. */
    public void advanceOutputs(LivingEntity entity, boolean firstPerson,
                               boolean epicFightActionActive) {
        RuntimeState state = stateFor(entity, false);
        if (state != null && !shouldAdvanceOutputs(
                ClientPreferences.animationEvaluationRateLimitHz(), entity.tickCount,
                state.lastTickCount, state.lastRenderTick)) {
            return;
        }
        sample(entity, 0.0F, firstPerson, null, epicFightActionActive,
                null, false, true);
    }

    static boolean shouldAdvanceOutputs(int rateHz, int tickCount,
                                        int lastEvaluationTick, int lastRenderTick) {
        if (lastEvaluationTick >= tickCount) {
            return false;
        }
        // END client ticks run before the next draw. While capped and recently
        // visible, let that draw supply the authoritative model-yaw/input basis.
        // Otherwise the fallback's vanilla basis repeatedly excites the same
        // secondary-motion filters, even though its pose is never displayed.
        // Resume offscreen outputs after one missed render tick; keep the same
        // elapsed timeline and physics state, and preserve the unlimited path.
        long renderAge = (long) tickCount - lastRenderTick;
        return rateHz <= 0 || renderAge < 0 || renderAge > 1;
    }

    /** Releases per-entity controller state and bound outputs when an entity unloads. */
    public void releaseEntity(LivingEntity entity) {
        pruneStates();
        RenderContextState<RuntimeState> removed = entity == null ? null
                : states.remove(new WeakIdentityKey<>(entity, null));
        if (removed != null) {
            removed.release(state -> {
                if (!state.preview) ClientScriptEvents.unbind(entity, state.scripts);
                state.reset(0.0D);
            });
        }
    }

    /** Releases every entity state before the owning converted mesh is discarded. */
    public void releaseAllEntities() {
        pruneStates();
        states.forEach((key, contexts) -> {
            LivingEntity entity = key.get();
            contexts.release(state -> {
                if (!state.preview && entity != null) ClientScriptEvents.unbind(entity, state.scripts);
                state.reset(0.0D);
            });
        });
        states.clear();
        pruneStates();
    }

    @Nullable
    private RuntimeState stateFor(LivingEntity entity, boolean preview) {
        if (entity == null) {
            return null;
        }
        pruneStates();
        RenderContextState<RuntimeState> contexts = states.get(new WeakIdentityKey<>(entity, null));
        return contexts == null ? null : contexts.get(preview);
    }

    private void pruneStates() {
        for (var collected = collectedStateEntities.poll(); collected != null;
             collected = collectedStateEntities.poll()) {
            states.remove(collected);
        }
    }

    /** Bone-subtree roots that replace the current logical hand item. */
    public Set<String> heldItemReplacementRoots(LivingEntity entity, InteractionHand hand) {
        return ClientHeldItemModelPreferences.usesYsm(entity, modelId, hand)
                ? customHeldItems.replacementRoots(entity, hand) : Set.of();
    }

    /** Whether the current custom bow action replaces Epic Fight's complete body pose. */
    public boolean replacesBodyPose(LivingEntity entity) {
        Set<InteractionHand> enabledHands = ysmReplacementHands(entity);
        if (enabledHands.isEmpty()) {
            return false;
        }
        RuntimeState state = stateFor(entity, false);
        boolean active = enabledHands.stream().anyMatch(hand ->
                customHeldItems.replacesBodyPose(entity, hand));
        if (active || state == null) {
            return active;
        }
        return state.fullBodyEnding != null
                && enabledHands.contains(state.fullBodyEnding.hand())
                || state.fullBodyObservation != null
                && enabledHands.contains(state.fullBodyObservation.hand());
    }

    /**
     * Whether an enabled held-item switch already owns, or will own on this frame,
     * the complete YSM pose. The unobserved comparison closes the renderer-before-
     * sample gap so the first changed-item frame cannot briefly use Epic Fight's body.
     */
    public boolean itemSwitchOwnsPose(LivingEntity entity) {
        return itemSwitchOwnsPose(entity, false);
    }

    public boolean itemSwitchOwnsPose(LivingEntity entity, boolean renderingInInventory) {
        Set<InteractionHand> enabledHands = ysmHeldItemAnimationHands(entity);
        if (enabledHands.isEmpty()) {
            return false;
        }
        RuntimeState runtime = stateFor(entity, renderingInInventory);
        double sampledNow = (entity.tickCount + Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false)) / 20.0D;
        double now = runtime == null ? sampledNow : Math.max(sampledNow, runtime.lastNow);
        if (runtime != null && runtime.itemSwitchState
                .hasPoseOwnershipPotential(enabledHands, now)) {
            return true;
        }
        AutomaticAnimationSelector.State selectorState = runtime == null
                ? new AutomaticAnimationSelector.State() : runtime.automaticState;
        return enabledHands.stream().anyMatch(hand ->
                automaticSelector.hasUnobservedHeldItemChange(
                        entity, hand, selectorState));
    }

    /** Whether an active roulette animation currently owns the complete YSM body pose. */
    public boolean rouletteOwnsPose(LivingEntity entity, float partialTick,
                                    boolean renderingInInventory) {
        OfficialRoamingVariables.RouletteState roulette =
                OfficialRoamingVariables.rouletteState(entity);
        if (!roulette.playing() || replacesBodyPose(entity)) {
            return false;
        }
        ClipProgram program = rouletteClip(roulette.animationName());
        if (!hasPoseableBone(program)) {
            return false;
        }
        RuntimeState state = stateFor(entity, renderingInInventory);
        double elapsed = 0.0D;
        if (state != null && !rouletteTimelineChanged(
                state.rouletteAnimation, state.rouletteGeneration, roulette)) {
            double sampledNow = (entity.tickCount + partialTick) / 20.0D;
            double now = stableSampleTime(entity.tickCount, sampledNow,
                    state.lastTickCount, state.lastNow);
            elapsed = Math.max(0.0D, now - state.rouletteStartedAt);
        }
        return rouletteTime(program, elapsed) >= 0.0F;
    }

    /** Whether a mounted/sitting YSM state currently owns the complete YSM body pose. */
    public boolean mountedOwnsPose(LivingEntity entity, boolean renderingInInventory) {
        if (!entity.isPassenger() || !SubEntityRenderPolicy.usesYsmVehicleForRider(entity)
                || replacesBodyPose(entity)) {
            return false;
        }
        RuntimeState state = stateFor(entity, renderingInInventory);
        if (state != null && state.publishedScratch != null
                && state.publishedScratch.frameMounted != null) {
            return true;
        }
        boolean hiddenMain = state != null && isHiddenScriptSlot(state, "player.main");
        boolean hiddenVehicle = state != null && isHiddenScriptSlot(state, "player.vehicle");
        Entity vehicle = entity.getVehicle();
        if (!hiddenMain) {
            String mainCandidate = mountedMainCandidate(entity, vehicle);
            if (mainCandidate != null && hasPoseableBone(automaticClips.get(mainCandidate))) {
                return true;
            }
        }
        if (!hiddenVehicle) {
            String vehicleClip = automaticSelector.vehicleClip(vehicle);
            if (vehicleClip != null && hasPoseableBone(automaticClips.get(vehicleClip))) {
                return true;
            }
            if (state != null) {
                MolangScriptRuntime.Output scriptVehicle = state.scriptOutputs.entrySet().stream()
                        .filter(entry -> channelKey(entry.getKey()).equals("player.vehicle"))
                        .map(Map.Entry::getValue)
                        .findFirst().orElse(null);
                if (scriptVehicle != null && scriptVehicle.overridden() && scriptVehicle.visible()
                        && hasPoseableBone(scriptClips.get(scriptVehicle.name()))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isHiddenScriptSlot(RuntimeState state, String channel) {
        return state.scriptOutputs.entrySet().stream()
                .anyMatch(entry -> channelKey(entry.getKey()).equals(channel)
                        && entry.getValue().overridden() && !entry.getValue().visible());
    }

    @Nullable
    private String mountedMainCandidate(LivingEntity entity, @Nullable Entity vehicle) {
        if (entity.isDeadOrDying() || entity.isAutoSpinAttack() || entity.isSleeping()) {
            return null;
        }
        String[] candidates = vehicle instanceof Boat
                ? new String[]{"boat", "ride", "sit"}
                : vehicle instanceof Pig
                ? new String[]{"ride_pig", "ride", "sit"}
                : new String[]{"ride", "sit"};
        for (String candidate : candidates) {
            if (automaticClips.containsKey(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean hasPoseableBone(@Nullable ClipProgram program) {
        return program != null && program.bones().stream()
                .anyMatch(bone -> bone.auxiliaryIndex() >= 0);
    }

    @Nullable
    private MountedPose resolveMountedPose(
            List<AutomaticAnimationSelector.ActiveClip> automatic,
            List<AnimationControllerProgram.ActiveAnimation> controlled,
            @Nullable AutomaticAnimationSelector.ActiveClip main,
            Map<String, MolangScriptRuntime.Output> scriptOutputs) {
        String primary = null;
        for (AutomaticAnimationSelector.ActiveClip active : automatic) {
            if (!isWholeModelMountedClip(active.name())) {
                continue;
            }
            ClipProgram program = automaticClips.get(active.name());
            if (program != null && movementTime(program, active.elapsed()) >= 0.0F
                    && hasPoseableBone(program)) {
                primary = active.name();
            }
        }
        if (primary == null) {
            for (AnimationControllerProgram.ActiveAnimation active : controlled) {
                if (!slot(normalize(active.controllerName()), "vehicle")
                        || !emitsControllerOutputs(active.weight())) {
                    continue;
                }
                ClipProgram program = active.instanceKey().startsWith("script/")
                        ? scriptClips.get(active.name())
                        : controllerClips.get(active.name());
                if (program != null && hasPoseableBone(program)) {
                    primary = "controller:" + active.name();
                } else if (active.instanceKey().startsWith("script/") && active.name().isEmpty()) {
                    primary = "controller:empty";
                }
            }
        }
        if (primary == null && !scriptOutputs.isEmpty()) {
            MolangScriptRuntime.Output scriptVehicle = scriptOutputs.entrySet().stream()
                    .filter(entry -> channelKey(entry.getKey()).equals("player.vehicle"))
                    .map(Map.Entry::getValue)
                    .findFirst().orElse(null);
            if (scriptVehicle != null && scriptVehicle.overridden() && scriptVehicle.visible()) {
                if (hasPoseableBone(scriptClips.get(scriptVehicle.name()))) {
                    primary = "script:" + scriptVehicle.name();
                } else if (scriptVehicle.name().isEmpty() && scriptVehicle.transition() != null) {
                    primary = "script:empty";
                }
            }
        }
        return primary == null ? null : new MountedPose(primary, main);
    }

    @Nullable
    private static AutomaticAnimationSelector.ActiveClip inferredMainClip(
            List<AutomaticAnimationSelector.ActiveClip> automatic,
            Map<String, String> automaticChannels) {
        if (!automaticChannels.isEmpty()) {
            for (AutomaticAnimationSelector.ActiveClip active : automatic) {
                String channel = automaticChannels.get(active.name());
                if (channel != null && channelKey(channel).equals("player.main")) {
                    return active;
                }
            }
        }
        for (AutomaticAnimationSelector.ActiveClip active : automatic) {
            if (isMainStateClipName(active.name())) {
                return active;
            }
        }
        return null;
    }

    private static boolean isMainStateClipName(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String normalized = normalize(name);
        return MAIN_STATE_CLIP_NAMES.contains(normalized)
                || ModAnimationClips.type(normalized) != null;
    }

    /** Uses the same native state, clip availability and owner preference as body sampling. */
    public boolean modAnimationOwnsPose(LivingEntity entity, float partialTick) {
        RuntimeState state = stateFor(entity, false);
        boolean hiddenMain = state != null && isHiddenScriptSlot(state, "player.main");
        return configuredModAnimation(entity, partialTick) != null
                && !hiddenMain && !replacesBodyPose(entity)
                && !rouletteOwnsPose(entity, partialTick, false);
    }

    @Nullable
    private ModAnimationSample configuredModAnimation(LivingEntity entity, float partialTick) {
        ModAnimationSample sample = ModAnimationResolver.sample(entity, partialTick);
        return sample != null && supportsModAnimation(sample.clipName())
                && ClientMovementAnimationPreferences.usesYsmMod(
                        entity, modelId, sample.type(), sample.clipName())
                ? sample : null;
    }

    boolean supportsModAnimation(String clipName) {
        return ModAnimationClips.type(clipName) != null
                && hasPoseableBone(automaticClips.get(clipName));
    }

    public Frame sample(LivingEntity entity, float partialTick, boolean firstPerson) {
        return sample(entity, partialTick, firstPerson, null, false);
    }

    public Frame sample(LivingEntity entity, float partialTick, boolean firstPerson,
                        @Nullable Float epicModelYaw) {
        return sample(entity, partialTick, firstPerson, epicModelYaw, false);
    }

    public Frame sample(LivingEntity entity, float partialTick, boolean firstPerson,
                        @Nullable Float epicModelYaw,
                        boolean epicFightActionActive) {
        return sample(entity, partialTick, firstPerson, epicModelYaw,
                epicFightActionActive, null);
    }

    public Frame sample(LivingEntity entity, float partialTick, boolean firstPerson,
                        @Nullable Float epicModelYaw,
                        boolean epicFightActionActive,
                        @Nullable MovementAnimationType renderedYsmMovement) {
        return sample(entity, partialTick, firstPerson, epicModelYaw,
                epicFightActionActive, renderedYsmMovement, false);
    }

    public Frame sample(LivingEntity entity, float partialTick, boolean firstPerson,
                        @Nullable Float epicModelYaw,
                        boolean epicFightActionActive,
                        @Nullable MovementAnimationType renderedYsmMovement,
                        boolean renderingInInventory) {
        return sample(entity, partialTick, firstPerson, epicModelYaw,
                epicFightActionActive, renderedYsmMovement, renderingInInventory, false);
    }

    private Frame sample(LivingEntity entity, float partialTick, boolean firstPerson,
                         @Nullable Float epicModelYaw,
                         boolean epicFightActionActive,
                         @Nullable MovementAnimationType renderedYsmMovement,
                         boolean renderingInInventory, boolean outputOnly) {
        // These addon-owned movements also block ordinary locomotion/item-switch
        // fallback, including callers that did not supply an Epic Fight action bit.
        epicFightActionActive |= EpicParCoolAnimationAccess.ownsMovementPose(entity);
        boolean preview = renderingInInventory && !firstPerson;
        pruneStates();
        RuntimeState state = states.computeIfAbsent(
                new WeakIdentityKey<>(entity, collectedStateEntities),
                ignored -> new RenderContextState<>()).getOrCreate(preview,
                () -> new RuntimeState(entity, modelId,
                        scriptSources, scriptClipInfo,
                        new EvaluationScratch(visibilityBones.size(), auxiliaryCount,
                                layout.rigBindings().hasAuthoredBranches()), preview));
        double sampledNow = (entity.tickCount + partialTick) / 20.0D;
        if (entity.tickCount < state.lastTickCount) {
            state.reset(sampledNow);
        }
        // Observe every real world draw, including a reused capped frame. A
        // fallback update or an inventory preview must not keep this marker alive.
        if (!outputOnly && !preview) {
            state.lastRenderTick = entity.tickCount;
        }
        // Minecraft may restore a smaller partial tick after closing a single-player
        // pause screen. Keep the sampled clock monotonic unless the entity tick itself
        // rewound, which indicates a real lifecycle reset.
        double now = stableSampleTime(entity.tickCount, sampledNow,
                state.lastTickCount, state.lastNow);
        float stablePartialTick = (float) Math.max(0.0D,
                Math.min(1.0D, now * 20.0D - entity.tickCount));
        OfficialRoamingVariables.RouletteState roulette =
                OfficialRoamingVariables.rouletteState(entity);
        ClipProgram rouletteClip = roulette.playing()
                ? rouletteClip(roulette.animationName()) : null;
        Set<InteractionHand> enabledReplacementHands = ysmReplacementHands(entity);
        Set<InteractionHand> activeReplacementHands =
                ysmActiveReplacementHands(entity);
        Set<InteractionHand> enabledItemAnimationHands =
                ysmHeldItemAnimationHands(entity);
        boolean fastRunToolsOnBack = EpicParCoolAnimationAccess.fastRunToolsOnBack(entity);
        MovementAnimationType synchronizedMovement = renderedYsmMovement == null
                ? ClientMovementAnimationPreferences.remoteMovementOverride(
                entity, modelId) : renderedYsmMovement;
        boolean ysmVehicle = !entity.isPassenger()
                || SubEntityRenderPolicy.usesYsmVehicleForRider(entity);
        AutomaticAnimationSelector.Selection selected =
                automaticSelector.select(entity, now, state.automaticState,
                        synchronizedMovement, ysmVehicle,
                        configuredModAnimation(entity, stablePartialTick));
        int evaluationRateHz = ClientPreferences.animationEvaluationRateLimitHz();
        EvaluationContext evaluationContext = evaluationRateHz <= 0 ? null
                : new EvaluationContext(firstPerson, hasModelYawReference(epicModelYaw),
                epicFightActionActive,
                renderedYsmMovement,
                selected.clips().stream().map(AutomaticAnimationSelector.ActiveClip::name)
                        .collect(java.util.stream.Collectors.toUnmodifiableList()),
                selected.main() == null ? null : selected.main().name(),
                selected.movement(), selected.modAnimation(), roulette,
                enabledReplacementHands, activeReplacementHands, enabledItemAnimationHands,
                ClientMovementAnimationPreferences.usesYsm(entity, modelId, selected.movement()),
                ClientMovementAnimationPreferences.usesNaturalLadderPose(
                        entity, modelId, selected.movement()),
                fastRunToolsOnBack,
                ClientHeldItemModelPreferences.usesYsm(entity, modelId, InteractionHand.MAIN_HAND),
                ClientHeldItemModelPreferences.usesYsm(entity, modelId, InteractionHand.OFF_HAND),
                entity.getVehicle() == null ? null : entity.getVehicle().getUUID(), ysmVehicle,
                OfficialConfigurationVariables.renderToken(entity, modelId));
        // select() observes transient item/restart edges even on skipped draws. Never
        // consume one without evaluating it; continuous partial-tick queries may wait.
        boolean forceEvaluation = evaluationRateHz > 0 && (state.scripts.hasPendingSyncs()
                || !selected.heldItemChanges().isEmpty()
                || selected.clips().stream().anyMatch(AutomaticAnimationSelector.ActiveClip::restarted)
                || state.itemSwitchState.needsEvaluation(now)
                || state.fullBodySwingState.needsEvaluation(now)
                || state.fullBodyEnding != null
                && fullBodyEndingWeight(now - state.fullBodyEnding.startedAt()) <= 0.0F
                || !preview && rouletteClip != null && !state.rouletteStopSent
                && rouletteClip.clip().playback() == AnimationClip.Playback.ONCE
                && now - state.rouletteStartedAt > rouletteClip.duration());
        if (!state.evaluationLimiter.shouldEvaluate(
                now, evaluationRateHz, evaluationContext, forceEvaluation)) {
            return reusableFrame(state);
        }
        boolean freshContext = evaluationRateHz > 0 && (forceEvaluation
                || !state.evaluationLimiter.currentContextMatches(evaluationContext));
        if (freshContext) {
            // Do not collect a worker result belonging to a previous owner/view/input.
            discardPendingEvaluation(state);
        }
        if (now > state.boneQuerySampledAt) {
            state.environment.boneQueries(state.displayedBoneQueries);
        }
        double elapsed = Math.max(0.0D, now - state.startedAt);
        double deltaTime = evaluationDeltaTime(now, state.lastNow, evaluationRateHz);
        // A skipped draw must not consume elapsed time or mark tick outputs as run.
        state.lastTickCount = entity.tickCount;
        state.lastNow = now;
        // Player roulette audio is already started by official YSM. EFTLM bypasses
        // that renderer for maids, so the converted maid path must own its copy.
        state.rouletteSoundOutputEnabled = !preview && compatOwnsRouletteSound(
                entity instanceof Player);
        double rouletteElapsed = state.rouletteElapsed(roulette, now);
        state.selectRouletteClip(rouletteClip);
        state.reportRoulette(entity, roulette, rouletteClip != null);
        float activeRouletteTime = rouletteClip != null && rouletteElapsed >= 0.0D
                ? rouletteTime(rouletteClip, rouletteElapsed) : -1.0F;
        if (epicFightActionActive && rouletteClip != null && activeRouletteTime >= 0.0F) {
            state.silenceTimeline(rouletteClip.clip().name(), activeRouletteTime);
        }
        ClipProgram effectiveRouletteClip = epicFightActionActive ? null : rouletteClip;
        boolean activePoseableRoulette = effectiveRouletteClip != null
                && activeRouletteTime >= 0.0F && hasPoseableBone(effectiveRouletteClip);
        state.restrictFullBodyHands(enabledReplacementHands);
        state.environment.renderingContext(preview, false, false);
        state.environment.update(stablePartialTick, firstPerson, deltaTime);
        // Publish the same official snapshot used above, before init/update/sync and
        // Controller selection. A missing local roulette clip must not change this flag.
        state.scripts.playingExtraAnimation(roulette.playing());
        state.environment.movement(selected.movement());
        state.environment.fullBodyReferenceYaw(epicModelYaw);
        state.environment.customBowAim(null, null);
        state.environment.clipTime(0.0D);
        state.environment.soundScope("model/scripts");
        state.scripts.frame(now, state.environment);
        AutomaticAnimationSelector.Selection builtInSelection = selected;
        boolean builtinBodyAction = controllerProgram.hasBuiltinControllers()
                && (!customFullBodyHands(filterDisabledItemReplacementClips(
                entity, selected.clips(), enabledReplacementHands)).isEmpty()
                || state.fullBodyObservation != null
                && state.fullBodyObservation.action() == AnimationConditionMatcher.ItemAction.USE
                || state.fullBodyEnding != null
                && fullBodyEndingWeight(now - state.fullBodyEnding.startedAt()) > 0.0F
                || state.fullBodySwingState.playback != null
                && (!state.fullBodySwingState.endpointPublished
                || now - state.fullBodySwingState.playback.startedAt()
                <= state.fullBodySwingState.playback.duration()));
        boolean builtinItemSwitch = !epicFightActionActive && selected.modAnimation() == null
                && !activePoseableRoulette
                && !builtinBodyAction && selected.main() != null
                && (state.itemSwitchState.hasPotential(enabledItemAnimationHands, now)
                || selected.heldItemChanges().stream().anyMatch(enabledItemAnimationHands::contains));
        boolean builtinMovement = !builtinBodyAction && (selected.modAnimation() != null
                || !epicFightActionActive && !activePoseableRoulette
                && selected.main() != null && selected.movement() != null
                && ClientMovementAnimationPreferences.usesYsm(entity, modelId, selected.movement()));
        boolean builtinMounted = !epicFightActionActive && !builtinBodyAction
                && !activePoseableRoulette && !builtinMovement
                && (selected.clips().stream().anyMatch(active ->
                isWholeModelMountedClip(active.name())
                        && hasPoseableBone(automaticClips.get(active.name())))
                || entity.isPassenger() && ysmVehicle && hasVehicleController);
        boolean builtinFullBodyHold = (builtinMovement || builtinMounted
                || !builtinBodyAction && activePoseableRoulette)
                && !(builtinMovement && stowsItemsDuringYsmRun(
                selected.movement(), selected.modAnimation(), fastRunToolsOnBack));
        if (state.scripts.controllers().stream().anyMatch(controllerProgram::hasBuiltinController)) {
            controllerProgram.prepareBuiltins(now, state.environment, state.controllerState,
                    name -> controllerOutputsEnabled(name, activeReplacementHands,
                            enabledItemAnimationHands, builtinItemSwitch, builtinFullBodyHold),
                    name -> legacyControllerOutputsEnabled(name, activeReplacementHands,
                            enabledItemAnimationHands, builtinItemSwitch, false));
        }
        state.scratch.automaticChannels = controllerProgram.hasBuiltinControllers()
                || layout.rigBindings().hasAuthoredBranches()
                ? automaticChannels(selected) : Map.of();
        selected = selectScriptControllers(selected, state.scripts, state.scriptOutputs,
                state.environment, now, elapsed, state.controllerState);
        List<AutomaticAnimationSelector.ActiveClip> rawAutomatic =
                filterDisabledItemReplacementClips(entity, selected.clips(),
                        enabledReplacementHands);
        state.fullBodyInputHands = customFullBodyInputHands(rawAutomatic);
        List<AutomaticAnimationSelector.ActiveClip> selectedAutomatic =
                updateFullBodySwingPlayback(rawAutomatic, now,
                        state.fullBodySwingState);
        FullBodyEnding fullBodyEnding = updateFullBodyEnding(
                state, selectedAutomatic, now);
        Set<InteractionHand> fullBodyHands = customFullBodyHands(
                selectedAutomatic);
        boolean itemSwitchBlocked = epicFightActionActive || selected.modAnimation() != null
                || !fullBodyHands.isEmpty()
                || fullBodyEnding != null || activePoseableRoulette;
        observeItemSwitchEdges(selected.clips(), selected.heldItemChanges(), now,
                itemSwitchBlocked, state.itemSwitchState);
        RoulettePose roulettePose = !epicFightActionActive
                && fullBodyHands.isEmpty() && fullBodyEnding == null
                && activePoseableRoulette
                ? new RoulettePose(effectiveRouletteClip, activeRouletteTime,
                selected.main(), roulette.generation())
                : null;
        MovementPose movementPose = !epicFightActionActive
                && fullBodyHands.isEmpty() && fullBodyEnding == null
                && roulettePose == null
                && selected.main() != null && selected.movement() != null
                && ClientMovementAnimationPreferences.usesYsm(
                entity, modelId, selected.movement())
                ? new MovementPose(selected.main(), selected.movement()) : null;
        // Parkour bridges may mark these same native motions as Epic Fight actions.
        // This only replaces the displayed mesh, never the gameplay armature.
        if (selected.modAnimation() != null && selected.main() != null
                && fullBodyHands.isEmpty() && fullBodyEnding == null && roulettePose == null) {
            movementPose = new MovementPose(selected.main(), null, selected.modAnimation());
        }
        MovementItemRenderPolicy itemRenderPolicy = movementItemRenderPolicy(
                entity, movementPose, fastRunToolsOnBack);
        boolean customBowHeadYaw = shouldUseCustomBowHeadYaw(
                !fullBodyHands.isEmpty(), fullBodyEnding != null,
                fullBodyEnding != null && fullBodyEnding.compositeSnapshot() != null);
        Float visualFacingYaw = customBowHeadYaw
                ? entity.getViewYRot(stablePartialTick) : null;
        state.environment.movement(selected.movement());
        state.environment.customBowAim(visualFacingYaw, epicModelYaw);
        Set<InteractionHand> attackReplacementHands = customAttackSoundHands(entity);
        state.environment.attackReplacementHands(attackReplacementHands);
        state.reportFullBody(entity, selectedAutomatic, fullBodyEnding, fullBodyHands,
                stablePartialTick, visualFacingYaw, epicModelYaw);
        boolean prospectiveItemSwitch = !itemSwitchBlocked && selected.main() != null
                && state.itemSwitchState.hasPotential(
                enabledItemAnimationHands, now);
        boolean prelimMounted = !epicFightActionActive
                && fullBodyHands.isEmpty() && fullBodyEnding == null
                && roulettePose == null && movementPose == null
                && (resolveMountedPose(selectedAutomatic, List.of(),
                selected.main(), state.scriptOutputs) != null
                || entity.isPassenger() && ysmVehicle && hasVehicleController);
        boolean prelimFullBodyHold = (movementPose != null || prelimMounted || roulettePose != null)
                && !itemRenderPolicy.suppressHeldItemPose();
        AnimationControllerProgram.Selection controllerSelection =
                controllerProgram.selectObserved(
                        now, state.environment, state.controllerState,
                        name -> controllerOutputsEnabled(
                                name, activeReplacementHands,
                                enabledItemAnimationHands,
                                prospectiveItemSwitch, prelimFullBodyHold),
                        name -> legacyControllerOutputsEnabled(
                                name, activeReplacementHands,
                                enabledItemAnimationHands,
                                prospectiveItemSwitch, false));
        final MountedPose mountedPose = !epicFightActionActive
                && fullBodyHands.isEmpty() && fullBodyEnding == null
                && roulettePose == null && movementPose == null
                ? resolveMountedPose(selectedAutomatic,
                controllerSelection.outputActive(), selected.main(), state.scriptOutputs)
                : null;
        final boolean ysmFullBodyActive = movementPose != null
                || mountedPose != null || roulettePose != null;
        final boolean ysmFullBodyHold = ysmFullBodyActive
                && !itemRenderPolicy.suppressHeldItemPose();
        state.enabledScriptOutputs = state.scriptOutputs.keySet().stream()
                .filter(name -> controllerOutputsEnabled(name, activeReplacementHands,
                        enabledItemAnimationHands, prospectiveItemSwitch, ysmFullBodyHold))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        controllerSelection = mergeScriptControllers(controllerSelection, state.scriptOutputs,
                state.enabledScriptOutputs::contains);
        ItemSwitchPose itemSwitchPose = updateItemSwitchPose(
                selected.clips(), controllerSelection.allActive(),
                selected.main(), selected.movement(),
                enabledItemAnimationHands, now, itemSwitchBlocked,
                state.itemSwitchState);
        HoldClipSelection holdSelection =
                filterInactiveOrdinaryHoldClips(
                        entity, selectedAutomatic, itemSwitchPose,
                        ysmFullBodyActive, itemRenderPolicy.suppressHeldItemPose());
        List<AutomaticAnimationSelector.ActiveClip> automatic = holdSelection.clips();
        state.scratch.authoredOnlyHoldClips = holdSelection.authoredOnlyClips();
        LinkedHashSet<String> authoredOnlyControllers = new LinkedHashSet<>();
        controllerSelection.outputActive().stream()
                .map(AnimationControllerProgram.ActiveAnimation::controllerName)
                .filter(name -> !legacyControllerOutputsEnabled(name, activeReplacementHands,
                        enabledItemAnimationHands, prospectiveItemSwitch, ysmFullBodyHold))
                .map(ParallelAnimationProgram::channelKey)
                .forEach(authoredOnlyControllers::add);
        state.enabledScriptOutputs.stream()
                .filter(name -> !legacyControllerOutputsEnabled(name, activeReplacementHands,
                        enabledItemAnimationHands, prospectiveItemSwitch, ysmFullBodyHold))
                .map(ParallelAnimationProgram::channelKey)
                .forEach(authoredOnlyControllers::add);
        state.scratch.authoredOnlyControllerOutputs = Set.copyOf(authoredOnlyControllers);
        state.prepareAutomaticTimelines(automatic, automaticSelector.names());
        state.environment.fullBodyReferenceYaw(
                movementPose == null && itemSwitchPose == null
                        && mountedPose == null && roulettePose == null
                        ? null : epicModelYaw);
        List<AnimationControllerProgram.ActiveAnimation> controlled =
                controllerSelection.outputActive();
        state.attackSoundRouteHands = attackSoundRouteHands(
                automatic, controlled, attackReplacementHands);
        Set<String> controllerTimelineKeys = new LinkedHashSet<>(controllerProgram.activeKeys(controlled));
        controllerSelection.allActive().stream()
                .filter(active -> active.instanceKey().startsWith("script/"))
                .map(AnimationControllerProgram.ActiveAnimation::instanceKey)
                .forEach(controllerTimelineKeys::add);
        state.prepareControllerTimelines(controllerTimelineKeys);
        synchronizeSuppressedScriptTimelines(state, builtInSelection,
                controllerSelection, elapsed);
        collectCompletedEvaluation(state);
        boolean mountedFullBody = mountedPose != null;
        boolean rouletteFullBody = roulettePose != null;
        boolean currentFullBodyOwner = !fullBodyHands.isEmpty()
                || fullBodyEnding != null || movementPose != null
                || itemSwitchPose != null || mountedFullBody || rouletteFullBody;
        boolean leavingPublishedFullBody = state.publishedFrame != null
                && state.publishedFrame.replaceEpicFightPose()
                && !currentFullBodyOwner;
        ClipProgram passiveRouletteClip = roulettePose == null ? effectiveRouletteClip : null;
        boolean workerEligible = !preview && entity != Minecraft.getInstance().player
                && !freshContext
                && scriptSources.isEmpty()
                && !controllerProgram.hasBuiltinControllers()
                && !state.environment.hasTypedVariables()
                && !epicFightActionActive
                && !mountedFullBody
                && !rouletteFullBody
                && !leavingPublishedFullBody
                && customFullBodyHands(automatic).isEmpty()
                && fullBodyEnding == null
                && movementPose == null
                && itemSwitchPose == null
                && asyncSafe(automatic, controlled, passiveRouletteClip);
        if (!workerEligible) {
            discardPendingEvaluation(state);
            evaluate(elapsed, automatic, controlled, fullBodyEnding, movementPose,
                    itemRenderPolicy, itemSwitchPose, mountedPose, roulettePose,
                    passiveRouletteClip, activeRouletteTime,
                    state.environment, state, state.scratch, state.scriptOutputs);
            state.publishedFrame = frame(state.scratch);
            state.publishedScratch = state.scratch;
        } else {
            fireActiveTimelines(elapsed, automatic, controlled, passiveRouletteClip,
                    rouletteElapsed, state.environment, state);
            if (state.publishedFrame == null) {
                evaluate(elapsed, automatic, controlled, null, null, null,
                        passiveRouletteClip, rouletteElapsed,
                        state.environment, null, state.scratch);
                state.publishedFrame = frame(state.scratch);
                state.publishedScratch = state.scratch;
            }
            double interval = lodIntervalSeconds(entity, stablePartialTick);
            if (state.pendingEvaluation == null
                    && now + 1.0E-6D >= state.lastScheduledAt + interval) {
                scheduleEvaluation(state, elapsed, automatic, controlled,
                        passiveRouletteClip, rouletteElapsed, now);
            }
        }
        if (!preview && rouletteClip != null
                && state.shouldStopRoulette(rouletteClip, rouletteElapsed)) {
            OfficialRoamingVariables.stopLocalRouletteAnimation(entity);
        }
        state.evaluationLimiter.evaluated(now, evaluationRateHz, evaluationContext);
        return state.publishedFrame;
    }

    private static Frame reusableFrame(RuntimeState state) {
        Frame previous = state.publishedFrame;
        // A same-context worker may finish between admissions. Publishing its result
        // runs no animation/scripts and avoids adding an entire interval of latency.
        collectCompletedEvaluation(state);
        if (state.publishedFrame != previous) {
            // The displayed pose changed even though the evaluation clock did not.
            state.boneQuerySampledAt = Double.NEGATIVE_INFINITY;
        }
        return state.publishedFrame;
    }

    static boolean hasModelYawReference(@Nullable Float modelYaw) {
        // Tick-only output updates have no renderer yaw. Their pose uses vanilla's
        // body-relative queries and cannot be reused by a draw using Epic Fight's
        // model-relative bow/movement correction, even at the same animation time.
        // Track availability, not the continuously interpolated angle, so ordinary
        // aimed render samples can still share the configured evaluation cadence.
        return modelYaw != null && Float.isFinite(modelYaw);
    }

    static double evaluationDeltaTime(double now, double lastNow, int rateHz) {
        // Preserve the original stall clamp in unlimited mode. A capped evaluation
        // also includes its deliberate wait, otherwise a 1 Hz model integrating
        // query.delta_time would advance by only 0.25 seconds on each update.
        double maximumDelta = 0.25D + (rateHz > 0 ? 1.0D / rateHz : 0.0D);
        return lastNow < 0.0D ? 0.0D
                : Math.min(maximumDelta, Math.max(0.0D, now - lastNow));
    }

    /** Whether this frame needs a canonical model-space snapshot for next-frame queries. */
    public boolean needsBoneQueryPublication(LivingEntity entity) {
        return needsBoneQueryPublication(entity, false);
    }

    public boolean needsBoneQueryPublication(LivingEntity entity, boolean renderingInInventory) {
        RuntimeState state = stateFor(entity, renderingInInventory);
        return state != null && state.environment.boneQueriesRequested()
                && state.lastNow != state.boneQuerySampledAt;
    }

    /** Publish once after model-space composition; never expose a camera-space rebase. */
    public void publishBoneQueries(LivingEntity entity, OpenMatrix4f[] complete,
                                   Set<String> hiddenBones) {
        publishBoneQueries(entity, complete, hiddenBones, false);
    }

    public void publishBoneQueries(LivingEntity entity, OpenMatrix4f[] complete,
                                   Set<String> hiddenBones, boolean renderingInInventory) {
        if (!needsBoneQueryPublication(entity, renderingInInventory)) return;
        RuntimeState state = stateFor(entity, renderingInInventory);
        state.displayedBoneQueries = DisplayedBoneQueries.capture(
                layout, complete, state.displayedBoneQueries, hiddenBones);
        state.boneQuerySampledAt = state.lastNow;
    }

    AutomaticAnimationSelector.Selection selectScriptControllers(
            AutomaticAnimationSelector.Selection selected, MolangScriptRuntime scripts,
            Map<String, MolangScriptRuntime.Output> outputs,
            ExpressionEngine.Environment environment, double now, double elapsed) {
        return selectScriptControllers(selected, scripts, outputs, environment, now, elapsed, null);
    }

    private AutomaticAnimationSelector.Selection selectScriptControllers(
            AutomaticAnimationSelector.Selection selected, MolangScriptRuntime scripts,
            Map<String, MolangScriptRuntime.Output> outputs,
            ExpressionEngine.Environment environment, double now, double elapsed,
            @Nullable AnimationControllerProgram.RuntimeState controllers) {
        outputs.clear();
        if (scripts.controllers().isEmpty()) return selected;
        List<AutomaticAnimationSelector.ActiveClip> automatic = new ArrayList<>(selected.clips());
        AutomaticAnimationSelector.ActiveClip main = selected.main();
        for (String channel : scripts.controllers().stream()
                .sorted(Comparator.comparingInt(ParallelAnimationProgram::scriptControllerStage)
                        .thenComparing(java.util.function.Function.identity())).toList()) {
            // A script customizes the built-in provider. An explicitly authored
            // Bedrock controller replaces that provider and retains precedence.
            if (!supportsScriptController(channel)) continue;
            if (controllerProgram.hasController(channel)
                    && (controllers == null || !controllerProgram.builtinActive(channel, controllers))) {
                if (controllerProgram.hasBuiltinController(channel)) scripts.deactivateController(channel);
                continue;
            }
            AutomaticAnimationSelector.ActiveClip fallback = selected.clips().stream()
                    .filter(active -> scriptChannel(active, selected.main()).equals(channelKey(channel)))
                    .findFirst().orElse(null);
            String fallbackName = fallback == null ? "" : fallback.name();
            double fallbackElapsed = fallback == null ? elapsed : fallback.elapsed();
            if (fallback == null && channel.contains("parallel")) {
                fallbackName = parallelClips.stream().map(program -> program.clip().name())
                        .filter(name -> channelKey("player." + name).equals(channelKey(channel)))
                        .findFirst().orElse("");
            }
            MolangScriptRuntime.Output output = scripts.controller(
                    channel, fallbackName, fallbackElapsed, now, environment);
            outputs.put(channel, output);
            if (output.overridden()) {
                automatic.removeIf(active -> scriptChannel(active, selected.main()).equals(channelKey(channel)));
                if (channelKey(channel).equals("player.main")) {
                    main = output.visible() ? new AutomaticAnimationSelector.ActiveClip(
                            output.name(), output.elapsed(), false) : null;
                }
            }
        }
        return new AutomaticAnimationSelector.Selection(automatic, main,
                selected.movement(), selected.heldItemChanges(), selected.modAnimation());
    }

    static String scriptChannel(AutomaticAnimationSelector.ActiveClip active,
                                        AutomaticAnimationSelector.ActiveClip main) {
        if (active == main) return "player.main";
        String name = active.name().split("[:$#]", 2)[0];
        name = switch (name) {
            case "swing_hand", "swing_offhand" -> "swing";
            case "use_mainhand", "use_offhand" -> "use";
            case "head", "chest", "legs", "feet" -> "armor_" + name;
            default -> name;
        };
        return channelKey("player." + name);
    }

    private static Map<String, String> automaticChannels(AutomaticAnimationSelector.Selection selection) {
        Map<String, String> result = new HashMap<>();
        selection.clips().forEach(active -> result.put(active.name(), scriptChannel(active, selection.main())));
        return Map.copyOf(result);
    }

    private static String channelKey(String channel) {
        return normalize(channel).replaceAll("_(\\d+)$", "$1");
    }

    static boolean supportsScriptController(String channel) {
        String name = channelKey(channel);
        return SCRIPT_WORLD_CONTROLLERS.contains(name)
                || name.matches("player\\.(?:pre_)?parallel[0-7]");
    }

    private static int scriptControllerStage(String channel) {
        return controllerStage(channel);
    }

    private static boolean scriptOverrides(RuntimeState state, String channel) {
        return state != null && scriptOverrides(state.scriptOutputs, channel);
    }

    static boolean scriptOverrides(Map<String, MolangScriptRuntime.Output> outputs, String channel) {
        return outputs.entrySet().stream().anyMatch(entry ->
                entry.getValue().overridden() && channelKey(entry.getKey()).equals(channelKey(channel)));
    }

    AnimationControllerProgram.Selection mergeScriptControllers(
            AnimationControllerProgram.Selection selected,
            Map<String, MolangScriptRuntime.Output> outputs,
            java.util.function.Predicate<String> enabled) {
        List<AnimationControllerProgram.ActiveAnimation> observed = new ArrayList<>();
        List<AnimationControllerProgram.ActiveAnimation> output = new ArrayList<>();
        selected.allActive().stream().filter(active -> controllerProgram.hasBuiltinController(active.controllerName())
                        || !scriptOverrides(outputs, active.controllerName()))
                .forEach(observed::add);
        selected.outputActive().stream().filter(active -> controllerProgram.hasBuiltinController(active.controllerName())
                        || !scriptOverrides(outputs, active.controllerName()))
                .forEach(output::add);
        outputs.forEach((channel, scripted) -> {
            // An empty built-in slot still needs its last layer to fade back to the
            // preceding layers. This entry carries pose state only, never a timeline.
            boolean emptyEnding = !scripted.overridden() && scripted.name().isEmpty()
                    && scripted.transition() != null && scripted.transition().progress() < 1.0F;
            if (!emptyEnding && (!scripted.overridden() || !scriptClips.containsKey(scripted.name()))) return;
            AnimationControllerProgram.ActiveAnimation active = new AnimationControllerProgram.ActiveAnimation(
                    channel, "script/" + channel + '/' + (emptyEnding
                    ? "empty-" + scripted.transition().generation() : scripted.generation()),
                    scripted.name(), scripted.elapsed(), scripted.weight(), false, Map.of());
            observed.add(active);
            if ((scripted.visible() || emptyEnding) && enabled.test(channel)) output.add(active);
        });
        return new AnimationControllerProgram.Selection(output, observed);
    }

    private void synchronizeSuppressedScriptTimelines(RuntimeState state,
            AutomaticAnimationSelector.Selection builtIn,
            AnimationControllerProgram.Selection selected, double elapsed) {
        if (state.scriptOutputs.isEmpty()) return;
        Set<String> visible = controllerProgram.activeKeys(selected.outputActive());
        for (AnimationControllerProgram.ActiveAnimation active : selected.allActive()) {
            if (active.instanceKey().startsWith("script/") && !visible.contains(active.instanceKey())) {
                state.silenceTimeline(active.instanceKey(), (float) active.elapsed());
            }
        }
        for (AutomaticAnimationSelector.ActiveClip active : builtIn.clips()) {
            ClipProgram program = automaticClips.get(active.name());
            if (program != null && scriptOverrides(state, scriptChannel(active, builtIn.main()))) {
                state.silenceTimeline(active.name(), active == builtIn.main()
                        ? movementTime(program, active.elapsed()) : automaticTime(program, active.elapsed()));
            }
        }
        for (ClipProgram program : parallelClips) {
            if (scriptOverrides(state, "player." + program.clip().name())) {
                state.silenceTimeline(program.clip().name(), localTime(program, elapsed));
            }
        }
    }

    private ClipProgram automaticProgram(String name) {
        ClipProgram program = automaticClips.get(name);
        return program == null ? scriptClips.get(name) : program;
    }

    private record ParallelLayer(String channel, ClipProgram nativeProgram,
                                 AnimationControllerProgram.ActiveAnimation controlled) { }

    private void evaluateParallelLayers(boolean before, double elapsed,
            List<AnimationControllerProgram.ActiveAnimation> controlled,
            ExpressionEngine.Environment environment, RuntimeState state,
            PoseScratch target, EvaluationScratch scratch) {
        List<ParallelLayer> layers = new ArrayList<>();
        for (ClipProgram program : parallelClips) {
            String channel = "player." + program.clip().name();
            if (ControllerOrder.preParallel(channel) == before
                    && !controllerProgram.hasController(channel)
                    && !scriptOverrides(scratch.scriptOutputs, channel)) {
                // Native parallel0 and the documented player.parallel_0 name denote
                // the same slot. Compare its documented name with dynamic layers.
                layers.add(new ParallelLayer(channel.replaceAll("parallel_?(\\d)$", "parallel_$1"),
                        program, null));
            }
        }
        for (AnimationControllerProgram.ActiveAnimation active : controlled) {
            if (ControllerOrder.parallel(active.controllerName())
                    && ControllerOrder.preParallel(active.controllerName()) == before) {
                layers.add(new ParallelLayer(active.controllerName(), null, active));
            }
        }
        layers.sort(Comparator.comparing(ParallelLayer::channel, ControllerOrder.comparator()));
        for (ParallelLayer layer : layers) {
            if (layer.nativeProgram() != null) {
                ClipProgram program = layer.nativeProgram();
                evaluateProgram(program, localTime(program, elapsed), environment,
                        state, target, ApplyMode.PARALLEL, scratch);
                continue;
            }
            AnimationControllerProgram.ActiveAnimation active = layer.controlled();
            String channel = active.controllerName();
            if (active.builtinSlot() != null) {
                evaluateBuiltinSlot(active.builtinSlot(), active.blendViaShortestPath(), environment, state, scratch);
                continue;
            }
            if (controllerProgram.hasBuiltinController(channel)) continue;
            if (!active.instanceKey().startsWith("script/")) {
                evaluateControllerLayer(active, scratch.frameCustomFullBody, false, false,
                        environment, state, scratch, target);
                continue;
            }
            ClipProgram program = scriptClips.get(active.name());
            if (program != null) evaluateProgram(program, (float) active.elapsed(), environment,
                    state, target, ApplyMode.PARALLEL, active.weight(), false,
                    active.instanceKey(), true, scratch);
            else if (active.name().isEmpty()) applyEmptyScriptTransition(
                    active.instanceKey(), target, ApplyMode.PARALLEL, scratch);
        }
    }

    private void scheduleEvaluation(RuntimeState state, double elapsed,
                                    List<AutomaticAnimationSelector.ActiveClip> automatic,
                                    List<AnimationControllerProgram.ActiveAnimation> controlled,
                                    ClipProgram rouletteClip, double rouletteElapsed,
                                    double now) {
        Set<Integer> variableSlots = new LinkedHashSet<>();
        Set<Integer> querySlots = new LinkedHashSet<>();
        collectDependencies(automatic, controlled, rouletteClip, variableSlots, querySlots);
        SnapshotExpressionEnvironment snapshot = SnapshotExpressionEnvironment.capture(
                state.environment, variableSlots, querySlots);
        EvaluationScratch working = state.spareWorkerScratch == null
                ? new EvaluationScratch(visibilityBones.size(), auxiliaryCount,
                        layout.rigBindings().hasAuthoredBranches())
                : state.spareWorkerScratch;
        working.automaticChannels = state.scratch.automaticChannels;
        working.authoredOnlyHoldClips = state.scratch.authoredOnlyHoldClips;
        working.authoredOnlyControllerOutputs = state.scratch.authoredOnlyControllerOutputs;
        state.spareWorkerScratch = null;
        List<AutomaticAnimationSelector.ActiveClip> automaticCopy = List.copyOf(automatic);
        List<AnimationControllerProgram.ActiveAnimation> controlledCopy = List.copyOf(controlled);
        state.lastScheduledAt = now;
        state.pendingEvaluation = CompletableFuture.supplyAsync(() -> {
            evaluate(elapsed, automaticCopy, controlledCopy, null, null, null,
                    rouletteClip, rouletteElapsed,
                    snapshot, null, working);
            return new AsyncResult(frame(working), working);
        }, ANIMATION_WORKERS);
    }

    private static void collectCompletedEvaluation(RuntimeState state) {
        CompletableFuture<AsyncResult> pending = state.pendingEvaluation;
        if (pending == null || !pending.isDone()) {
            return;
        }
        state.pendingEvaluation = null;
        try {
            AsyncResult result = pending.join();
            EvaluationScratch previous = state.publishedScratch;
            state.publishedFrame = result.frame();
            state.publishedScratch = result.scratch();
            if (previous != null && previous != state.scratch
                    && previous != result.scratch()) {
                state.spareWorkerScratch = previous;
            }
        } catch (RuntimeException exception) {
            CompatMod.LOG.debug("YSM-EF Compat: asynchronous Molang evaluation failed", exception);
        }
    }

    private static void discardPendingEvaluation(RuntimeState state) {
        if (state.pendingEvaluation != null) {
            state.pendingEvaluation.cancel(false);
            state.pendingEvaluation = null;
        }
    }

    private boolean asyncSafe(List<AutomaticAnimationSelector.ActiveClip> automatic,
                              List<AnimationControllerProgram.ActiveAnimation> controlled,
                              ClipProgram rouletteClip) {
        if (parallelClips.stream().anyMatch(program -> !program.asyncSafe())) {
            return false;
        }
        for (AutomaticAnimationSelector.ActiveClip active : automatic) {
            ClipProgram program = automaticClips.get(active.name());
            if (program != null && !program.asyncSafe()) {
                return false;
            }
        }
        for (AnimationControllerProgram.ActiveAnimation active : controlled) {
            ClipProgram program = controllerClips.get(active.name());
            if (program != null && !program.asyncSafe()) {
                return false;
            }
        }
        return rouletteClip == null || rouletteClip.asyncSafe();
    }

    private void collectDependencies(
            List<AutomaticAnimationSelector.ActiveClip> automatic,
            List<AnimationControllerProgram.ActiveAnimation> controlled,
            ClipProgram rouletteClip, Set<Integer> variables, Set<Integer> queries) {
        parallelClips.forEach(program -> collectDependencies(program, variables, queries));
        automatic.forEach(active -> collectDependencies(
                automaticClips.get(active.name()), variables, queries));
        controlled.forEach(active -> collectDependencies(
                controllerClips.get(active.name()), variables, queries));
        collectDependencies(rouletteClip, variables, queries);
    }

    private static void collectDependencies(ClipProgram program, Set<Integer> variables,
                                            Set<Integer> queries) {
        if (program != null) {
            variables.addAll(program.variableSlots());
            queries.addAll(program.querySlots());
        }
    }

    private static double lodIntervalSeconds(LivingEntity entity, float partialTick) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null || minecraft.level != entity.level()) {
            return 0.0D;
        }
        net.minecraft.world.phys.Vec3 camera =
                minecraft.gameRenderer.getMainCamera().getPosition();
        double x = net.minecraft.util.Mth.lerp(partialTick, entity.xOld, entity.getX());
        double y = net.minecraft.util.Mth.lerp(partialTick, entity.yOld, entity.getY());
        double z = net.minecraft.util.Mth.lerp(partialTick, entity.zOld, entity.getZ());
        double distanceSquared = camera.distanceToSqr(x, y, z);
        return lodIntervalSeconds(distanceSquared);
    }

    static double lodIntervalSeconds(double distanceSquared) {
        if (distanceSquared <= 16.0D * 16.0D) {
            return 0.0D;
        }
        if (distanceSquared <= 32.0D * 32.0D) {
            return 1.0D / 20.0D;
        }
        if (distanceSquared <= 64.0D * 64.0D) {
            return 2.0D / 20.0D;
        }
        return 4.0D / 20.0D;
    }

    Frame sampleAt(double elapsed, ExpressionEngine.Environment environment) {
        evaluate(elapsed, List.of(), List.of(), null, null, null,
                null, 0.0D, environment, null, testScratch);
        return frame(testScratch);
    }

    Frame sampleAt(double elapsed, String rouletteAnimation, double rouletteElapsed,
                   ExpressionEngine.Environment environment) {
        evaluate(elapsed, List.of(), List.of(), null, null, null,
                rouletteClip(rouletteAnimation), rouletteElapsed,
                environment, null, testScratch);
        return frame(testScratch);
    }

    Frame sampleAutomaticAt(double elapsed, List<String> animationNames,
                            ExpressionEngine.Environment environment) {
        return sampleAutomaticAt(elapsed, animationNames, null, environment);
    }

    Frame sampleAutomaticAt(double elapsed, List<String> animationNames,
                            @Nullable String mainAnimation,
                            ExpressionEngine.Environment environment) {
        return sampleAutomaticAt(elapsed, animationNames, mainAnimation, Set.of(), environment);
    }

    Frame sampleAutomaticAt(double elapsed, List<String> animationNames,
                            @Nullable String mainAnimation,
                            Set<String> authoredOnlyHoldClips,
                            ExpressionEngine.Environment environment) {
        List<AutomaticAnimationSelector.ActiveClip> active = animationNames.stream()
                .map(ParallelAnimationProgram::normalize)
                .map(name -> new AutomaticAnimationSelector.ActiveClip(name, elapsed, false))
                .toList();
        AutomaticAnimationSelector.ActiveClip main = mainAnimation == null ? null
                : active.stream().filter(clip -> clip.name().equals(normalize(mainAnimation)))
                .findFirst().orElse(null);
        testScratch.automaticChannels = main == null ? Map.of()
                : automaticChannels(new AutomaticAnimationSelector.Selection(
                active, main, null, Set.of()));
        testScratch.authoredOnlyHoldClips = Set.copyOf(authoredOnlyHoldClips);
        evaluate(elapsed, active, List.of(), null, null, null,
                null, 0.0D, environment, null, testScratch);
        return frame(testScratch);
    }

    Frame sampleControllersAt(double now, ExpressionEngine.Environment environment,
                              AnimationControllerProgram.RuntimeState controllerState) {
        List<AnimationControllerProgram.ActiveAnimation> controlled =
                controllerProgram.select(now, environment, controllerState);
        evaluate(now, List.of(), controlled, null, null, null,
                null, 0.0D, environment, null, testScratch);
        return frame(testScratch);
    }

    Frame sampleScriptControllersAt(double now,
            AutomaticAnimationSelector.Selection selected,
            ExpressionEngine.Environment environment, MolangScriptRuntime scripts,
            AnimationControllerProgram.RuntimeState controllerState,
            boolean movementEnabled) {
        return sampleScriptControllersAt(now, selected, environment, scripts, controllerState,
                movementEnabled, false);
    }

    Frame sampleScriptControllersAt(double now,
            AutomaticAnimationSelector.Selection selected,
            ExpressionEngine.Environment environment, MolangScriptRuntime scripts,
            AnimationControllerProgram.RuntimeState controllerState,
            boolean movementEnabled, boolean naturalLadderRequested) {
        return sampleScriptControllersAt(now, selected, null, 0.0D,
                environment, scripts, controllerState, movementEnabled,
                naturalLadderRequested);
    }

    Frame sampleScriptControllersAt(double now,
            AutomaticAnimationSelector.Selection selected,
            @Nullable String rouletteAnimation, double rouletteElapsed,
            ExpressionEngine.Environment environment, MolangScriptRuntime scripts,
            AnimationControllerProgram.RuntimeState controllerState,
            boolean movementEnabled, boolean naturalLadderRequested) {
        scripts.frame(now, environment);
        if (scripts.controllers().stream().anyMatch(controllerProgram::hasBuiltinController)) {
            controllerProgram.prepareBuiltins(now, environment, controllerState, ignored -> true);
        }
        testScratch.automaticChannels = controllerProgram.hasBuiltinControllers()
                || layout.rigBindings().hasAuthoredBranches()
                ? automaticChannels(selected) : Map.of();
        Map<String, MolangScriptRuntime.Output> outputs = new LinkedHashMap<>();
        selected = selectScriptControllers(selected, scripts, outputs, environment, now, now, controllerState);
        AnimationControllerProgram.Selection controlled = mergeScriptControllers(
                controllerProgram.selectObserved(now, environment, controllerState, ignored -> true),
                outputs, ignored -> true);
        ClipProgram roulette = rouletteClip(rouletteAnimation);
        float localRouletteTime = roulette != null && rouletteElapsed >= 0.0D
                ? rouletteTime(roulette, rouletteElapsed) : -1.0F;
        boolean poseableRoulette = localRouletteTime >= 0.0F && hasPoseableBone(roulette);
        RoulettePose roulettePose = poseableRoulette
                ? new RoulettePose(roulette, localRouletteTime, selected.main(), 0L)
                : null;
        MovementPose movement = roulettePose == null && movementEnabled && selected.main() != null
                && selected.movement() != null
                ? new MovementPose(selected.main(), selected.movement()) : null;
        MountedPose mounted = roulettePose == null && movement == null
                ? resolveMountedPose(selected.clips(), controlled.outputActive(),
                selected.main(), outputs)
                : null;
        ClipProgram main = movement == null ? null : automaticProgram(movement.active().name());
        MovementItemRenderPolicy ladder = naturalLadderRequested && movement != null
                && main != null && main.authoredLeftArmPose()
                && isDedicatedLadderClip(movement.movement(), movement.active().name())
                ? new MovementItemRenderPolicy(true, true, Set.of(), Set.of()) : MovementItemRenderPolicy.NONE;
        evaluate(now, selected.clips(), controlled.outputActive(), null, movement,
                ladder, null, mounted, roulettePose,
                poseableRoulette ? null : roulette, localRouletteTime,
                environment, null, testScratch, outputs);
        return frame(testScratch);
    }

    private Set<InteractionHand> ysmReplacementHands(LivingEntity entity) {
        LinkedHashSet<InteractionHand> result = new LinkedHashSet<>();
        for (InteractionHand hand : InteractionHand.values()) {
            if (ClientHeldItemModelPreferences.usesYsm(entity, modelId, hand)
                    && customHeldItems.replacesAttackItem(entity, hand)) {
                result.add(hand);
            }
        }
        return Set.copyOf(result);
    }

    private MovementItemRenderPolicy movementItemRenderPolicy(
            LivingEntity entity, @Nullable MovementPose movementPose,
            boolean fastRunToolsOnBack) {
        if (movementPose != null && stowsItemsDuringYsmRun(
                movementPose.movement(), movementPose.modAnimation(), fastRunToolsOnBack)) {
            return new MovementItemRenderPolicy(false, true, Set.of(),
                    hiddenHeldItemRoots(entity));
        }
        if (movementPose == null || movementPose.movement() == null
                || !movementPose.movement().isLadder()) {
            return MovementItemRenderPolicy.NONE;
        }
        boolean naturalRequested =
                ClientMovementAnimationPreferences.usesNaturalLadderPose(
                        entity, modelId, movementPose.movement());
        ClipProgram main = automaticProgram(movementPose.active().name());
        if (naturalRequested) {
            // An idle fallback may animate an arm but is not a ladder pose. Models
            // without a dedicated ladder arm pose keep their established HOLD layer.
            if (main == null || !isDedicatedLadderClip(
                    movementPose.movement(), movementPose.active().name())
                    || !main.authoredLeftArmPose()) {
                return MovementItemRenderPolicy.NONE;
            }
            return new MovementItemRenderPolicy(true, true, Set.of(), hiddenHeldItemRoots(entity));
        }
        LinkedHashSet<InteractionHand> ordinaryItems = new LinkedHashSet<>();
        for (InteractionHand hand : InteractionHand.values()) {
            if (!entity.getItemInHand(hand).isEmpty()
                    && !(ClientHeldItemModelPreferences.usesYsm(
                    entity, modelId, hand)
                    && customHeldItems.replacesHeldItemAtRest(entity, hand))) {
                ordinaryItems.add(hand);
            }
        }
        return ordinaryItems.isEmpty() ? MovementItemRenderPolicy.NONE
                : new MovementItemRenderPolicy(false, false, ordinaryItems, Set.of());
    }

    static boolean stowsItemsDuringYsmRun(
            @Nullable MovementAnimationType movement, @Nullable ModAnimationType modAnimation,
            boolean fastRunToolsOnBack) {
        // The native fast-run owner and actual tool parents are authoritative. A
        // model may use the configured ordinary RUN when its ParCool clip is absent.
        // Ladder item placement must continue to follow its existing display policy.
        return fastRunToolsOnBack && (movement == MovementAnimationType.RUN
                || movement == null && modAnimation == ModAnimationType.PARCOOL);
    }

    private Set<String> hiddenHeldItemRoots(LivingEntity entity) {
        LinkedHashSet<String> roots = new LinkedHashSet<>();
        for (InteractionHand hand : InteractionHand.values()) {
            if (ClientHeldItemModelPreferences.usesYsm(entity, modelId, hand)) {
                roots.addAll(customHeldItems.heldItemReplacementRoots(entity, hand));
            }
        }
        return Set.copyOf(roots);
    }

    private List<AutomaticAnimationSelector.ActiveClip>
    filterDisabledItemReplacementClips(
            LivingEntity entity,
            List<AutomaticAnimationSelector.ActiveClip> automatic,
            Set<InteractionHand> enabledHands) {
        if (automatic.isEmpty()) {
            return automatic;
        }
        List<AutomaticAnimationSelector.ActiveClip> result = new ArrayList<>(automatic.size());
        for (AutomaticAnimationSelector.ActiveClip active : automatic) {
            InteractionHand hand = customHeldItems.replacementHand(active.name());
            boolean disabledReplacement = hand != null
                    && !enabledHands.contains(hand)
                    && customHeldItems.replacesAttackItem(entity, hand);
            if (!disabledReplacement) {
                result.add(active);
            }
        }
        return result.size() == automatic.size() ? automatic : List.copyOf(result);
    }

    /**
     * An ordinary Epic Fight item borrows its model's HOLD clip for the resolved
     * equip window and while a configured YSM movement owns the body. Official YSM
     * always composes HOLD after its movement main; retaining that body layer keeps
     * weapon-side arms and locators authored by the model without replacing the
     * Epic Fight item. Outside those windows humanoid output remains filtered so
     * disabled switch rules cannot leak pose, sound, particle, or timeline output.
     * A native branch may retain numeric-only HOLD channels and their input dataflow.
     * An ordinary movement HOLD is evaluated pose-only, avoiding a false timeline restart
     * merely because the player began moving.
     */
    private HoldClipSelection
    filterInactiveOrdinaryHoldClips(
            LivingEntity entity,
            List<AutomaticAnimationSelector.ActiveClip> automatic,
            @Nullable ItemSwitchPose itemSwitchPose,
            boolean ysmMovementActive,
            boolean suppressHeldItemPose) {
        if (automatic.isEmpty()) {
            return new HoldClipSelection(automatic, Set.of());
        }
        Set<InteractionHand> switchingHands = itemSwitchPose == null
                ? Set.of() : itemSwitchPose.hands();
        List<AutomaticAnimationSelector.ActiveClip> result =
                new ArrayList<>(automatic.size());
        Set<String> authoredOnly = new LinkedHashSet<>();
        for (AutomaticAnimationSelector.ActiveClip active : automatic) {
            InteractionHand hand = holdHand(active.name());
            boolean keep = hand == null || (!suppressHeldItemPose
                    && keepsHeldItemHoldClip(
                    customHeldItems.replacesHeldItemAtRest(entity, hand),
                    switchingHands.contains(hand), ysmMovementActive));
            if (keep) {
                result.add(active);
            } else if (layout.rigBindings().hasAuthoredBranches()) {
                result.add(active);
                authoredOnly.add(active.name());
            }
        }
        return new HoldClipSelection(result.size() == automatic.size()
                ? automatic : List.copyOf(result), Set.copyOf(authoredOnly));
    }

    static boolean keepsHeldItemHoldClip(
            boolean modelAuthoredReplacement, boolean switchAnimationActive) {
        return keepsHeldItemHoldClip(
                modelAuthoredReplacement, switchAnimationActive, false);
    }

    static boolean keepsHeldItemHoldClip(
            boolean modelAuthoredReplacement, boolean switchAnimationActive,
            boolean ysmMovementActive) {
        return modelAuthoredReplacement || switchAnimationActive
                || ysmMovementActive;
    }

    private boolean controllerOutputsEnabled(
            String controllerName, Set<InteractionHand> replacementHands,
            Set<InteractionHand> itemAnimationHands,
            boolean itemSwitchActive) {
        return controllerOutputsEnabled(controllerName, replacementHands,
                itemAnimationHands, itemSwitchActive, false);
    }

    private boolean controllerOutputsEnabled(
            String controllerName, Set<InteractionHand> replacementHands,
            Set<InteractionHand> itemAnimationHands,
            boolean itemSwitchActive, boolean ysmFullBodyActive) {
        return legacyControllerOutputsEnabled(controllerName, replacementHands,
                itemAnimationHands, itemSwitchActive, ysmFullBodyActive)
                || layout.rigBindings().hasAuthoredBranches()
                && !heldItemControllerHands.containsKey(normalize(controllerName))
                && !ControllerOrder.dynamic(controllerName)
                && !holdControllerHands(controllerName).isEmpty();
    }

    private boolean legacyControllerOutputsEnabled(
            String controllerName, Set<InteractionHand> replacementHands,
            Set<InteractionHand> itemAnimationHands,
            boolean itemSwitchActive) {
        return legacyControllerOutputsEnabled(controllerName, replacementHands,
                itemAnimationHands, itemSwitchActive, false);
    }

    private boolean legacyControllerOutputsEnabled(
            String controllerName, Set<InteractionHand> replacementHands,
            Set<InteractionHand> itemAnimationHands,
            boolean itemSwitchActive, boolean ysmFullBodyActive) {
        Set<InteractionHand> customHands =
                heldItemControllerHands.get(normalize(controllerName));
        boolean customEnabled = customHands != null
                && customHands.stream().anyMatch(replacementHands::contains);
        // Dynamic insertion controllers are independent layers, not native HOLD
        // providers. Their auxiliary output does not require an item-switch edge.
        Set<InteractionHand> holdHands = ControllerOrder.dynamic(controllerName)
                ? Set.of() : holdControllerHands(controllerName);
        return keepsHeldItemControllerOutputs(customHands != null, customEnabled,
                holdHands, itemAnimationHands, itemSwitchActive, ysmFullBodyActive);
    }

    static boolean keepsHeldItemControllerOutputs(
            boolean customController, boolean customEnabled,
            Set<InteractionHand> holdHands,
            Set<InteractionHand> itemAnimationHands,
            boolean itemSwitchActive) {
        return keepsHeldItemControllerOutputs(customController, customEnabled,
                holdHands, itemAnimationHands, itemSwitchActive, false);
    }

    static boolean keepsHeldItemControllerOutputs(
            boolean customController, boolean customEnabled,
            Set<InteractionHand> holdHands,
            Set<InteractionHand> itemAnimationHands,
            boolean itemSwitchActive,
            boolean ysmFullBodyActive) {
        if (!holdHands.isEmpty()) {
            return customEnabled || ysmFullBodyActive || itemSwitchActive
                    && holdHands.stream().anyMatch(itemAnimationHands::contains);
        }
        return !customController || customEnabled;
    }

    private Set<InteractionHand> customAttackSoundHands(LivingEntity entity) {
        LinkedHashSet<InteractionHand> result = new LinkedHashSet<>();
        for (InteractionHand hand : InteractionHand.values()) {
            if (ClientHeldItemModelPreferences.usesYsm(entity, modelId, hand)
                    && customHeldItems.replaces(entity, hand)
                    && AnimationConditionMatcher.swingSignal(entity, hand).active()) {
                result.add(hand);
            }
        }
        return Set.copyOf(result);
    }

    private Set<InteractionHand> attackSoundRouteHands(
            List<AutomaticAnimationSelector.ActiveClip> automatic,
            List<AnimationControllerProgram.ActiveAnimation> controlled,
            Set<InteractionHand> replacementHands) {
        if (replacementHands.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<InteractionHand> result = new LinkedHashSet<>();
        for (AutomaticAnimationSelector.ActiveClip active : automatic) {
            InteractionHand hand = customHeldItems.replacementHand(active.name());
            ClipProgram program = automaticClips.get(active.name());
            if (hand != null && replacementHands.contains(hand)
                    && customHeldItems.clipAction(active.name())
                    == AnimationConditionMatcher.ItemAction.SWING
                    && hasSoundOutput(program)) {
                result.add(hand);
            }
        }
        for (AnimationControllerProgram.ActiveAnimation active : controlled) {
            InteractionHand hand = EntityAnimationEnvironment.attackHandForScope(
                    "controller/" + active.controllerName(), replacementHands);
            if (hand != null && emitsControllerOutputs(active.weight())
                    && hasSoundOutput(controllerClips.get(active.name()))) {
                result.add(hand);
            }
        }
        return Set.copyOf(result);
    }

    private static boolean hasSoundOutput(ClipProgram program) {
        return program != null && hasSoundOutput(program.clip());
    }

    private static boolean hasSoundOutput(AnimationClip clip) {
        if (clip == null) {
            return false;
        }
        if (!clip.soundEffects().isEmpty()) {
            return true;
        }
        return clip.timeline().stream()
                .flatMap(event -> event.statements().stream())
                .map(statement -> statement.toLowerCase(Locale.ROOT))
                .anyMatch(statement -> statement.contains("ysm.play_sound"));
    }

    static boolean emitsControllerOutputs(float weight) {
        return Float.isFinite(weight) && Math.abs(weight) > EPSILON;
    }

    Frame sampleAutomaticWithEndingAt(
            double elapsed, List<String> animationNames,
            String endingAnimation, double endingElapsed, float endingWeight,
            ExpressionEngine.Environment environment) {
        return sampleAutomaticWithEndingAt(elapsed, animationNames,
                endingAnimation, endingElapsed, endingWeight,
                environment, environment);
    }

    Frame sampleAutomaticWithEndingAt(
            double elapsed, List<String> animationNames,
            String endingAnimation, double endingElapsed, float endingWeight,
            ExpressionEngine.Environment capturedEnvironment,
            ExpressionEngine.Environment environment) {
        List<AutomaticAnimationSelector.ActiveClip> active = animationNames.stream()
                .map(ParallelAnimationProgram::normalize)
                .map(name -> new AutomaticAnimationSelector.ActiveClip(
                        name, elapsed, false))
                .toList();
        String endingName = normalize(endingAnimation);
        InteractionHand hand = customHeldItems.replacementHand(endingName);
        PoseLayerSnapshot snapshot = captureAutomaticLayer(
                endingName, endingElapsed, capturedEnvironment);
        FullBodyEnding ending = hand == null ? null : new FullBodyEnding(
                new AutomaticAnimationSelector.ActiveClip(
                        endingName, endingElapsed, false),
                hand, 0.0D, endingWeight, snapshot, null);
        evaluate(elapsed, active, List.of(), ending, null, null,
                null, 0.0D, environment, null, testScratch);
        return frame(testScratch);
    }

    Frame sampleAutomaticOwnershipEndingAt(
            double sourceElapsed, List<String> sourceAnimations,
            double targetElapsed, List<String> targetAnimations,
            String endingAnimation, float endingWeight,
            ExpressionEngine.Environment sourceEnvironment,
            ExpressionEngine.Environment targetEnvironment) {
        String endingName = normalize(endingAnimation);
        InteractionHand hand = customHeldItems.replacementHand(endingName);
        PoseLayerSnapshot actionSnapshot = captureAutomaticLayer(
                endingName, sourceElapsed, sourceEnvironment);
        List<AutomaticAnimationSelector.ActiveClip> source = sourceAnimations.stream()
                .map(ParallelAnimationProgram::normalize)
                .map(name -> new AutomaticAnimationSelector.ActiveClip(
                        name, sourceElapsed, false))
                .toList();
        evaluate(sourceElapsed, source, List.of(), null, null, null,
                null, 0.0D, sourceEnvironment, null, testScratch);
        FullBodyCompositeSnapshot composite = new FullBodyCompositeSnapshot(
                testScratch.wholeModelPose.positions.length);
        composite.capture(testScratch);

        List<AutomaticAnimationSelector.ActiveClip> target = targetAnimations.stream()
                .map(ParallelAnimationProgram::normalize)
                .map(name -> new AutomaticAnimationSelector.ActiveClip(
                        name, targetElapsed, false))
                .toList();
        FullBodyEnding ending = hand == null ? null : new FullBodyEnding(
                new AutomaticAnimationSelector.ActiveClip(
                        endingName, sourceElapsed, false),
                hand, 0.0D, endingWeight, actionSnapshot,
                composite.copyIfValid());
        evaluate(targetElapsed, target, List.of(), ending, null, null,
                null, 0.0D, targetEnvironment, null, testScratch);
        return frame(testScratch);
    }

    @Nullable
    private PoseLayerSnapshot captureAutomaticLayer(
            String animationName, double elapsed,
            ExpressionEngine.Environment environment) {
        ClipProgram program = automaticClips.get(animationName);
        if (program == null) {
            return null;
        }
        float localTime = automaticTime(program, elapsed);
        if (localTime < 0.0F) {
            return null;
        }
        resetScratch(testScratch);
        PoseLayerSnapshot snapshot = new PoseLayerSnapshot(
                testScratch.wholeModelPose.positions.length,
                testScratch.visibilityScales.length);
        boolean applied = evaluateProgram(program, localTime, environment,
                null, testScratch.wholeModelPose, ApplyMode.FULL_BODY,
                testScratch, snapshot);
        return applied ? snapshot : null;
    }

    Frame sampleAutomaticAndControllersAt(
            double now, List<String> animationNames,
            ExpressionEngine.Environment environment,
            AnimationControllerProgram.RuntimeState controllerState) {
        List<AutomaticAnimationSelector.ActiveClip> automatic = animationNames.stream()
                .map(ParallelAnimationProgram::normalize)
                .map(name -> new AutomaticAnimationSelector.ActiveClip(name, now, false))
                .toList();
        List<AnimationControllerProgram.ActiveAnimation> controlled =
                controllerProgram.select(now, environment, controllerState);
        evaluate(now, automatic, controlled, null, null, null,
                null, 0.0D,
                environment, null, testScratch);
        return frame(testScratch);
    }

    Frame sampleMovementAt(
            double now, List<String> animationNames, String mainAnimation,
            MovementAnimationType movement,
            ExpressionEngine.Environment environment,
            AnimationControllerProgram.RuntimeState controllerState) {
        return sampleMovementAt(now, animationNames, mainAnimation, movement,
                false, environment, controllerState);
    }

    Frame sampleMovementAt(
            double now, List<String> animationNames, String mainAnimation,
            MovementAnimationType movement, boolean naturalLadderRequested,
            ExpressionEngine.Environment environment,
            AnimationControllerProgram.RuntimeState controllerState) {
        return sampleMovementAt(now, animationNames, mainAnimation, movement,
                naturalLadderRequested, Set.of(), Set.of(),
                environment, controllerState);
    }

    Frame sampleMovementAt(
            double now, List<String> animationNames, String mainAnimation,
            MovementAnimationType movement, boolean naturalLadderRequested,
            Set<InteractionHand> ladderItemsInHand,
            ExpressionEngine.Environment environment,
            AnimationControllerProgram.RuntimeState controllerState) {
        return sampleMovementAt(now, animationNames, mainAnimation, movement,
                naturalLadderRequested, ladderItemsInHand, Set.of(),
                environment, controllerState);
    }

    Frame sampleMovementAt(
            double now, List<String> animationNames, String mainAnimation,
            MovementAnimationType movement, boolean naturalLadderRequested,
            Set<InteractionHand> ladderItemsInHand,
            Set<String> hiddenYsmItemRoots,
            ExpressionEngine.Environment environment,
            AnimationControllerProgram.RuntimeState controllerState) {
        return sampleMovementAt(now, animationNames, mainAnimation, movement,
                naturalLadderRequested, ladderItemsInHand, hiddenYsmItemRoots, false,
                environment, controllerState);
    }

    Frame sampleMovementAt(
            double now, List<String> animationNames, String mainAnimation,
            MovementAnimationType movement, boolean naturalLadderRequested,
            Set<InteractionHand> ladderItemsInHand,
            Set<String> hiddenYsmItemRoots, boolean fastRunToolsOnBack,
            ExpressionEngine.Environment environment,
            AnimationControllerProgram.RuntimeState controllerState) {
        List<AutomaticAnimationSelector.ActiveClip> automatic = animationNames.stream()
                .map(ParallelAnimationProgram::normalize)
                .map(name -> new AutomaticAnimationSelector.ActiveClip(name, now, false))
                .toList();
        String normalizedMain = normalize(mainAnimation);
        AutomaticAnimationSelector.ActiveClip main = automatic.stream()
                .filter(active -> active.name().equals(normalizedMain))
                .findFirst().orElseThrow();
        List<AnimationControllerProgram.ActiveAnimation> controlled =
                controllerProgram.select(now, environment, controllerState);
        ClipProgram mainProgram = automaticClips.get(main.name());
        MovementItemRenderPolicy itemRenderPolicy = naturalLadderRequested
                && movement.isLadder() && mainProgram != null
                && isDedicatedLadderClip(movement, main.name())
                && mainProgram.authoredLeftArmPose()
                ? new MovementItemRenderPolicy(true, true, Set.of(), hiddenYsmItemRoots)
                : !naturalLadderRequested && movement.isLadder()
                && !ladderItemsInHand.isEmpty()
                ? new MovementItemRenderPolicy(false, false, ladderItemsInHand, Set.of())
                : MovementItemRenderPolicy.NONE;
        if (stowsItemsDuringYsmRun(movement, null, fastRunToolsOnBack)) {
            itemRenderPolicy = new MovementItemRenderPolicy(
                    false, true, Set.of(), hiddenYsmItemRoots);
        }
        evaluate(now, automatic, controlled, null,
                new MovementPose(main, movement), itemRenderPolicy,
                null, null, 0.0D,
                environment, null, testScratch);
        return frame(testScratch);
    }

    Frame sampleModAnimationAt(double now, ModAnimationSample sample,
                               ExpressionEngine.Environment environment) {
        return sampleModAnimationAt(now, sample, List.of(), false, Set.of(), environment);
    }

    Frame sampleModAnimationAt(double now, ModAnimationSample sample,
                               List<String> holdAnimations, boolean fastRunToolsOnBack,
                               Set<String> hiddenYsmItemRoots,
                               ExpressionEngine.Environment environment) {
        if (!supportsModAnimation(sample.clipName())) {
            return sampleAt(now, environment);
        }
        AutomaticAnimationSelector.ActiveClip main = automaticSelector.trackMod(
                new AutomaticAnimationSelector.State(), sample, now);
        List<AutomaticAnimationSelector.ActiveClip> automatic = new ArrayList<>();
        automatic.add(main);
        holdAnimations.stream().map(ParallelAnimationProgram::normalize)
                .map(name -> new AutomaticAnimationSelector.ActiveClip(name, now, false))
                .forEach(automatic::add);
        testScratch.automaticChannels = Map.of(main.name(), "player.main");
        List<AnimationControllerProgram.ActiveAnimation> controlled = controllerProgram.select(
                now, environment, new AnimationControllerProgram.RuntimeState());
        MovementItemRenderPolicy itemRenderPolicy =
                stowsItemsDuringYsmRun(null, sample.type(), fastRunToolsOnBack)
                ? new MovementItemRenderPolicy(false, true, Set.of(), hiddenYsmItemRoots)
                : MovementItemRenderPolicy.NONE;
        evaluate(now, automatic, controlled, null,
                new MovementPose(main, null, sample.type()), itemRenderPolicy,
                null, null, 0.0D, environment, null, testScratch);
        return frame(testScratch);
    }

    boolean supportsNaturalLadderPose(
            String animationName, MovementAnimationType movement) {
        ClipProgram program = automaticClips.get(normalize(animationName));
        return program != null
                && isDedicatedLadderClip(movement, animationName)
                && program.authoredLeftArmPose();
    }

    private static boolean isDedicatedLadderClip(
            MovementAnimationType movement, String clipName) {
        String clip = normalize(clipName);
        return switch (movement) {
            case LADDER_UP -> "ladder_up".equals(clip);
            case LADDER_DOWN -> "ladder_down".equals(clip);
            case LADDER_IDLE -> "ladder_stillness".equals(clip);
            default -> false;
        };
    }

    Frame sampleItemSwitchAt(
            double now, List<String> animationNames, String mainAnimation,
            @Nullable MovementAnimationType movement,
            Set<InteractionHand> switchingHands,
            Set<InteractionHand> enabledHands,
            ExpressionEngine.Environment environment,
            AnimationControllerProgram.RuntimeState controllerState) {
        List<AutomaticAnimationSelector.ActiveClip> automatic = animationNames.stream()
                .map(ParallelAnimationProgram::normalize)
                .map(name -> new AutomaticAnimationSelector.ActiveClip(
                        name, now, false))
                .toList();
        String normalizedMain = normalize(mainAnimation);
        AutomaticAnimationSelector.ActiveClip main = automatic.stream()
                .filter(active -> active.name().equals(normalizedMain))
                .findFirst().orElseThrow();
        List<AnimationControllerProgram.ActiveAnimation> controlled =
                controllerProgram.select(now, environment, controllerState);
        ItemSwitchPose itemSwitch = new ItemSwitchPose(
                main, movement, switchingHands, enabledHands, 1L);
        evaluate(now, automatic, controlled, null, null, itemSwitch,
                null, 0.0D, environment, null, testScratch);
        return frame(testScratch);
    }

    Frame sampleRouletteAt(
            double now, List<String> animationNames, @Nullable String mainAnimation,
            String rouletteAnimation, double rouletteElapsed,
            boolean epicFightActionActive,
            ExpressionEngine.Environment environment,
            AnimationControllerProgram.RuntimeState controllerState) {
        List<AutomaticAnimationSelector.ActiveClip> automatic = animationNames.stream()
                .map(ParallelAnimationProgram::normalize)
                .map(name -> new AutomaticAnimationSelector.ActiveClip(name, now, false))
                .toList();
        AutomaticAnimationSelector.ActiveClip main = mainAnimation == null ? null
                : automatic.stream()
                .filter(active -> active.name().equals(normalize(mainAnimation)))
                .findFirst().orElse(null);
        testScratch.automaticChannels = main == null ? Map.of()
                : automaticChannels(new AutomaticAnimationSelector.Selection(
                automatic, main, null, Set.of()));
        ClipProgram roulette = epicFightActionActive
                ? null : rouletteClip(rouletteAnimation);
        boolean activeRoulette = roulette != null && rouletteElapsed >= 0.0D
                && rouletteTime(roulette, rouletteElapsed) >= 0.0F
                && hasPoseableBone(roulette);
        List<AnimationControllerProgram.ActiveAnimation> controlled =
                controllerProgram.selectObserved(now, environment, controllerState,
                        name -> controllerOutputsEnabled(name, Set.of(), Set.of(),
                                false, activeRoulette),
                        name -> legacyControllerOutputsEnabled(name, Set.of(), Set.of(),
                                false, false))
                .outputActive();
        evaluate(now, automatic, controlled, null, null,
                MovementItemRenderPolicy.NONE, null, roulette, rouletteElapsed,
                environment, null, testScratch);
        return frame(testScratch);
    }

    Frame sampleMountedAt(
            double now, List<String> animationNames, @Nullable String mainAnimation,
            boolean epicFightActionActive,
            ExpressionEngine.Environment environment,
            AnimationControllerProgram.RuntimeState controllerState) {
        List<AutomaticAnimationSelector.ActiveClip> automatic = animationNames.stream()
                .map(ParallelAnimationProgram::normalize)
                .map(name -> new AutomaticAnimationSelector.ActiveClip(name, now, false))
                .toList();
        AutomaticAnimationSelector.ActiveClip main = mainAnimation == null ? null
                : automatic.stream()
                .filter(active -> active.name().equals(normalize(mainAnimation)))
                .findFirst().orElse(null);
        testScratch.automaticChannels = main == null ? Map.of()
                : automaticChannels(new AutomaticAnimationSelector.Selection(
                automatic, main, null, Set.of()));
        boolean mountedActive = !epicFightActionActive && (hasVehicleController
                || resolveMountedPose(automatic, List.of(), main, Map.of()) != null);
        List<AnimationControllerProgram.ActiveAnimation> controlled =
                controllerProgram.selectObserved(now, environment, controllerState,
                        name -> controllerOutputsEnabled(name, Set.of(), Set.of(),
                                false, mountedActive),
                        name -> legacyControllerOutputsEnabled(name, Set.of(), Set.of(),
                                false, false))
                .outputActive();
        MountedPose mounted = epicFightActionActive ? null
                : resolveMountedPose(automatic, controlled, main, Map.of());
        evaluate(now, automatic, controlled, null, null,
                MovementItemRenderPolicy.NONE, null, mounted, null, null, -1.0F,
                environment, null, testScratch, Map.of());
        return frame(testScratch);
    }

    float itemSwitchDuration(String animationName) {
        ClipProgram program = automaticClips.get(normalize(animationName));
        return program == null ? 0.0F : program.itemSwitchDuration();
    }

    float controllerItemSwitchDuration(String animationName) {
        ClipProgram program = controllerClips.get(normalize(animationName));
        return program == null ? 0.0F : program.itemSwitchDuration();
    }

    private Frame frame(EvaluationScratch scratch) {
        return new Frame(scratch.parallelPose.output, scratch.wholeModelPose.output,
                scratch.heldItemPose.output,
                scratch.replaceEpicFightPose, scratch.frameCustomFullBody,
                scratch.replaceEpicFightAnchors,
                scratch.suppressParallelDeltas,
                scratch.heldItemAnchorJoints,
                scratch.fullBodyBlendSource, scratch.fullBodyBlendWeight,
                scratch.movementPoseKey,
                Set.copyOf(scratch.itemSwitchHands),
                scratch.naturalLadderPose, scratch.suppressHeldItemPose,
                Set.copyOf(scratch.ladderItemsInHand),
                scratch.hiddenView,
                scratch.authoredPose == null ? null : scratch.authoredPose.output);
    }

    private void fireActiveTimelines(
            double elapsed, List<AutomaticAnimationSelector.ActiveClip> automatic,
            List<AnimationControllerProgram.ActiveAnimation> controlled,
            ClipProgram rouletteClip, double rouletteElapsed,
            ExpressionEngine.Environment environment, RuntimeState runtimeState) {
        Set<InteractionHand> pausedHoldHands = runtimeState.fullBodyInputHands;
        for (ClipProgram program : parallelClips) {
            if (program.clip().name().startsWith("pre_parallel")
                    && !scriptOverrides(runtimeState, "player." + program.clip().name())) {
                fireProgramTimeline(program, localTime(program, elapsed), environment,
                        runtimeState, program.clip().name(), true);
            }
        }
        for (AutomaticAnimationSelector.ActiveClip active : automatic) {
            ClipProgram program = automaticClips.get(active.name());
            if (program == null) {
                continue;
            }
            if (isPausedHoldClip(active.name(), pausedHoldHands)) {
                // Official YSM pauses and resets a hand's hold controller while its
                // use/swing controller owns the authored full-body bow pose. Keep the
                // hold rule available for item suppression, but do not emit its
                // timeline or let it resume from a stale local time on release.
                runtimeState.environment.stopSoundScope(program.clip().name());
                runtimeState.lastLocalTime.remove(program.clip().name());
                continue;
            }
            if (active.restarted()) {
                runtimeState.environment.stopSoundScope(program.clip().name());
                runtimeState.lastLocalTime.remove(program.clip().name());
            }
            float localTime = automaticTime(program, active.elapsed());
            if (runtimeState.scratch.authoredOnlyHoldClips.contains(active.name())) {
                runtimeState.silenceTimeline(program.clip().name(),
                        controllerTime(program, active.elapsed()));
                continue;
            }
            if (localTime >= 0.0F) {
                fireProgramTimeline(program, localTime, environment, runtimeState,
                        program.clip().name(), true);
            }
        }
        for (AnimationControllerProgram.ActiveAnimation active : controlled) {
            ClipProgram program = controllerClips.get(active.name());
            if (program == null) {
                continue;
            }
            float localTime = controllerTime(program, active.elapsed());
            if (runtimeState.scratch.authoredOnlyControllerOutputs.contains(
                    channelKey(active.controllerName()))) {
                runtimeState.silenceTimeline(active.instanceKey(), localTime);
                continue;
            }
            if (!emitsControllerOutputs(active.weight())) {
                // Bedrock controllers may list mutually exclusive clips with weights
                // such as ctrl.idle and !ctrl.idle. Keep the inactive clip's clock
                // current so reactivation does not replay past events, but never emit
                // its sounds, particles, or Molang timeline statements.
                runtimeState.environment.stopSoundScope(active.instanceKey());
                runtimeState.environment.stopParticleScope(active.instanceKey());
                runtimeState.lastLocalTime.put(active.instanceKey(), localTime);
                continue;
            }
            ExpressionEngine.Environment controllerEnvironment = active.stateVariables().isEmpty()
                    ? environment : new ControllerVariableEnvironment(
                    environment, active.stateVariables());
            fireProgramTimeline(program, localTime,
                    controllerEnvironment, runtimeState, active.instanceKey(), true);
        }
        if (rouletteClip != null && rouletteElapsed >= 0.0D) {
            float localTime = rouletteTime(rouletteClip, rouletteElapsed);
            if (localTime >= 0.0F) {
                fireProgramTimeline(rouletteClip, localTime, environment, runtimeState,
                        rouletteClip.clip().name(),
                        runtimeState.rouletteSoundOutputEnabled);
            }
        }
        for (ClipProgram program : parallelClips) {
            if (!program.clip().name().startsWith("pre_parallel")
                    && !scriptOverrides(runtimeState, "player." + program.clip().name())) {
                fireProgramTimeline(program, localTime(program, elapsed), environment,
                        runtimeState, program.clip().name(), true);
            }
        }
    }

    private static void fireProgramTimeline(
            ClipProgram program, float localTime, ExpressionEngine.Environment environment,
            RuntimeState runtimeState, String timelineKey, boolean soundOutputEnabled) {
        EntityAnimationEnvironment entityEnvironment = entityEnvironment(environment);
        if (entityEnvironment != null) {
            entityEnvironment.clipTime(localTime);
            entityEnvironment.soundScope(timelineKey);
        }
        SnapshotExpressionEnvironment snapshot = snapshotEnvironment(environment);
        if (snapshot != null) {
            snapshot.clipTime(localTime);
        }
        boolean previousSoundOutput = entityEnvironment == null
                || entityEnvironment.soundOutputEnabled();
        if (entityEnvironment != null) {
            entityEnvironment.soundOutputEnabled(soundOutputEnabled);
        }
        try {
            fireTimeline(program.clip(), timelineKey, localTime, environment,
                    runtimeState.lastLocalTime);
        } finally {
            if (entityEnvironment != null) {
                entityEnvironment.soundOutputEnabled(previousSoundOutput);
            }
        }
    }

    private void evaluate(double elapsed,
                          List<AutomaticAnimationSelector.ActiveClip> automatic,
                          List<AnimationControllerProgram.ActiveAnimation> controlled,
                          @Nullable FullBodyEnding fullBodyEnding,
                          @Nullable MovementPose movementPose,
                          @Nullable ItemSwitchPose itemSwitchPose,
                          ClipProgram rouletteClip, double rouletteElapsed,
                          ExpressionEngine.Environment environment,
                          RuntimeState runtimeState, EvaluationScratch scratch) {
        evaluate(elapsed, automatic, controlled, fullBodyEnding, movementPose,
                MovementItemRenderPolicy.NONE, itemSwitchPose, rouletteClip,
                rouletteElapsed, environment, runtimeState, scratch);
    }

    private void evaluate(double elapsed,
                          List<AutomaticAnimationSelector.ActiveClip> automatic,
                          List<AnimationControllerProgram.ActiveAnimation> controlled,
                          @Nullable FullBodyEnding fullBodyEnding,
                          @Nullable MovementPose movementPose,
                          MovementItemRenderPolicy itemRenderPolicy,
                          @Nullable ItemSwitchPose itemSwitchPose,
                          ClipProgram rouletteClip, double rouletteElapsed,
                          ExpressionEngine.Environment environment,
                          RuntimeState runtimeState, EvaluationScratch scratch) {
        evaluate(elapsed, automatic, controlled, fullBodyEnding, movementPose,
                itemRenderPolicy, itemSwitchPose, rouletteClip, rouletteElapsed,
                environment, runtimeState, scratch,
                runtimeState == null ? Map.of() : runtimeState.scriptOutputs);
    }

    private void evaluate(double elapsed,
                          List<AutomaticAnimationSelector.ActiveClip> automatic,
                          List<AnimationControllerProgram.ActiveAnimation> controlled,
                          @Nullable FullBodyEnding fullBodyEnding,
                          @Nullable MovementPose movementPose,
                          MovementItemRenderPolicy itemRenderPolicy,
                          @Nullable ItemSwitchPose itemSwitchPose,
                          ClipProgram rouletteClip, double rouletteElapsed,
                          ExpressionEngine.Environment environment,
                          RuntimeState runtimeState, EvaluationScratch scratch,
                          Map<String, MolangScriptRuntime.Output> scriptOutputs) {
        AutomaticAnimationSelector.ActiveClip inferredMain =
                inferredMainClip(automatic, scratch.automaticChannels);
        float localRouletteTime = rouletteClip != null && rouletteElapsed >= 0.0D
                ? rouletteTime(rouletteClip, rouletteElapsed) : -1.0F;
        boolean poseableRoulette = localRouletteTime >= 0.0F
                && hasPoseableBone(rouletteClip);
        RoulettePose roulettePose = poseableRoulette
                ? new RoulettePose(rouletteClip, localRouletteTime, inferredMain, 0L)
                : null;
        MountedPose mountedPose = roulettePose == null && movementPose == null
                ? resolveMountedPose(automatic, controlled, inferredMain, scriptOutputs)
                : null;
        evaluate(elapsed, automatic, controlled, fullBodyEnding, movementPose,
                itemRenderPolicy, itemSwitchPose, mountedPose, roulettePose,
                poseableRoulette ? null : rouletteClip, localRouletteTime,
                environment, runtimeState, scratch, scriptOutputs);
    }

    private void evaluate(double elapsed,
                          List<AutomaticAnimationSelector.ActiveClip> automatic,
                          List<AnimationControllerProgram.ActiveAnimation> controlled,
                          @Nullable FullBodyEnding fullBodyEnding,
                          @Nullable MovementPose movementPose,
                          MovementItemRenderPolicy itemRenderPolicy,
                          @Nullable ItemSwitchPose itemSwitchPose,
                          @Nullable MountedPose mountedPose,
                          @Nullable RoulettePose roulettePose,
                          @Nullable ClipProgram passiveRouletteClip,
                          float passiveRouletteTime,
                          ExpressionEngine.Environment environment,
                          RuntimeState runtimeState, EvaluationScratch scratch,
                          Map<String, MolangScriptRuntime.Output> scriptOutputs) {
        resetScratch(scratch);
        scratch.scriptOutputs = scriptOutputs;
        scratch.sampledScriptTransitions.clear();
        scratch.sampledBuiltinSlots.clear();
        scratch.sampledBuiltinProviders.clear();
        scratch.builtinProviders = automatic;
        scratch.frameElapsed = elapsed;
        // Visit paused slots only to preserve their numeric history under the current
        // ownership policy. They remain absent from audible/particle output selection
        // and never evaluate a clip or timeline while paused.
        List<AnimationControllerProgram.ActiveAnimation> poseControlled = null;
        for (Map.Entry<String, MolangScriptRuntime.Output> entry : scriptOutputs.entrySet()) {
            String channel = entry.getKey();
            MolangScriptRuntime.Output output = entry.getValue();
            if (output.transition() != null && output.transition().paused()
                    && !controllerProgram.hasBuiltinController(channel)
                    && scriptClips.containsKey(output.name())
                    && (runtimeState == null || runtimeState.enabledScriptOutputs.contains(channel))) {
                if (poseControlled == null) poseControlled = new ArrayList<>(controlled);
                poseControlled.add(new AnimationControllerProgram.ActiveAnimation(channel,
                        "script/" + channel + '/' + output.generation(), output.name(),
                        output.elapsed(), 0.0F, false, Map.of()));
            }
        }
        if (poseControlled != null) controlled = poseControlled;
        Set<InteractionHand> fullBodyHands = customFullBodyHands(automatic);
        Set<InteractionHand> pausedHoldHands = runtimeState == null
                ? customFullBodyInputHands(automatic)
                : runtimeState.fullBodyInputHands;
        boolean liveFullBodyPose = !fullBodyHands.isEmpty();
        boolean blendFullBodyToEpic = !liveFullBodyPose && fullBodyEnding != null
                && fullBodyEnding.compositeSnapshot() != null;
        // USE -> SWING remains one complete authored hierarchy. Once the final action
        // ends, however, evaluate the ordinary Epic-owned path exactly once and blend
        // the saved complete YSM skin toward it in AuxiliaryPoseMatrices.
        boolean customFullBodyPose = liveFullBodyPose
                || fullBodyEnding != null && !blendFullBodyToEpic;
        if (customFullBodyPose || blendFullBodyToEpic) {
            mountedPose = null;
            roulettePose = null;
        }
        scratch.frameMovement = movementPose;
        scratch.frameItemSwitch = itemSwitchPose;
        scratch.frameMounted = mountedPose;
        scratch.frameRoulette = roulettePose;
        scratch.frameCustomFullBody = customFullBodyPose;
        scratch.framePausedHands = pausedHoldHands;
        scratch.naturalLadderPose = itemRenderPolicy.naturalLadderPose();
        scratch.suppressHeldItemPose = itemRenderPolicy.suppressHeldItemPose();
        scratch.ladderItemsInHand.addAll(itemRenderPolicy.itemsInHand());
        if (itemSwitchPose != null) {
            scratch.itemSwitchHands.addAll(itemSwitchPose.hands());
        }
        scratch.mirrorOrdinaryMainhandBowSwitch = itemSwitchPose != null
                && itemSwitchPose.hands().contains(InteractionHand.MAIN_HAND)
                && automatic.stream().anyMatch(active ->
                isOrdinaryMainhandBowHold(active.name()));
        // Script-controlled locomotion already owns its authored entry duration.
        // Keep the outer EF ownership transition, but do not add a second fixed
        // three-tick blend on every clip change (including an authored zero seconds).
        boolean scriptMainTransition = scriptOutputs.entrySet().stream().anyMatch(entry ->
                channelKey(entry.getKey()).equals("player.main") && entry.getValue().transition() != null);
        String basePoseKey = roulettePose != null ? roulettePose.key()
                : movementPose != null
                ? (movementPose.modAnimation() != null ? movementPose.key()
                : scriptMainTransition ? "script-movement" : movementPose.key())
                : mountedPose != null
                ? (scriptMainTransition ? "script-mounted" : mountedPose.key())
                : null;
        scratch.movementPoseKey = itemSwitchPose != null
                ? (basePoseKey == null ? itemSwitchPose.key()
                : basePoseKey + '|' + itemSwitchPose.key())
                : basePoseKey;
        // Every full-body YSM state (custom bow, configured locomotion, item switch,
        // mounted/vehicle, and roulette/extra) is a single complete YSM composition.
        // Keep pre_parallel, main, hold, equipment, extra, and parallel layers in one
        // scratch hierarchy so later clips override earlier tracks and undo scale 0.
        PoseScratch authoredTarget = customFullBodyPose || movementPose != null
                || itemSwitchPose != null || mountedPose != null || roulettePose != null
                ? scratch.wholeModelPose : scratch.parallelPose;
        scratch.frameAuthoredTarget = authoredTarget;
        evaluateParallelLayers(true, elapsed, controlled, environment, runtimeState, authoredTarget, scratch);
        if (customFullBodyPose) {
            for (PoseLayer layer : orderedFullBodyLayers(
                    automatic, controlled, fullBodyEnding)) {
                if (layer.automatic() != null) {
                    evaluateAutomaticLayer(layer.automatic(), true, false, false,
                            false, false,
                            pausedHoldHands,
                            environment, runtimeState, scratch);
                } else if (layer.controlled() != null) {
                    evaluateControllerLayer(layer.controlled(), true, false, false,
                            environment, runtimeState, scratch);
                } else {
                    evaluateEndingFullBodyLayer(layer.ending(), environment, scratch);
                }
            }
        } else if (itemSwitchPose != null) {
            for (PoseLayer layer : orderedFullBodyLayers(
                    automatic, controlled, null)) {
                if (layer.automatic() != null) {
                    boolean switchMain = layer.automatic().name()
                            .equals(itemSwitchPose.main().name());
                    // Every automatic main-state clip is kept alive by official YSM,
                    // including idle clips whose Bedrock playback flag is ONCE. It is
                    // the structural body base while a HOLD transition owns the pose.
                    boolean movementMain = switchMain
                            || isWholeModelMountedClip(layer.automatic().name());
                    InteractionHand holdHand = holdHand(
                            layer.automatic().name());
                    boolean switchHold = holdHand != null
                            && itemSwitchPose.hands().contains(holdHand);
                    evaluateAutomaticLayer(layer.automatic(), false, movementMain,
                            itemSwitchPose.movement() != null || mountedPose != null,
                            switchMain || switchHold, true,
                            pausedHoldHands, environment, runtimeState, scratch);
                } else if (layer.controlled() != null) {
                    boolean movementController = (movementPose != null || mountedPose != null)
                            && isMovementMainController(
                            layer.controlled().controllerName());
                    evaluateControllerLayer(layer.controlled(), false,
                            movementController,
                            isItemSwitchController(
                                    layer.controlled().controllerName(),
                                    itemSwitchPose.hands()),
                            environment, runtimeState, scratch);
                }
            }
        } else if (movementPose != null) {
            for (PoseLayer layer : orderedFullBodyLayers(
                    automatic, controlled, null)) {
                if (layer.automatic() != null) {
                    boolean movementMain = layer.automatic().name()
                            .equals(movementPose.active().name());
                    evaluateAutomaticLayer(layer.automatic(), false, movementMain, true,
                            false, true,
                            pausedHoldHands, environment, runtimeState, scratch);
                } else if (layer.controlled() != null) {
                    evaluateControllerLayer(layer.controlled(), false,
                            isMovementMainController(layer.controlled().controllerName()), false,
                            environment, runtimeState, scratch);
                }
            }
        } else if (mountedPose != null || roulettePose != null) {
            AutomaticAnimationSelector.ActiveClip baseMain = roulettePose != null
                    ? roulettePose.main() : mountedPose.main();
            for (PoseLayer layer : orderedFullBodyLayers(
                    automatic, controlled, null)) {
                if (layer.automatic() != null) {
                    boolean fullBodyMain = baseMain != null
                            && layer.automatic().name().equals(baseMain.name())
                            || isWholeModelMountedClip(layer.automatic().name());
                    evaluateAutomaticLayer(layer.automatic(), false, fullBodyMain, true,
                            false, true,
                            pausedHoldHands, environment, runtimeState, scratch);
                } else if (layer.controlled() != null) {
                    evaluateControllerLayer(layer.controlled(), false,
                            isMovementMainController(layer.controlled().controllerName()), false,
                            environment, runtimeState, scratch);
                }
            }
        } else {
            for (PoseLayer layer : orderedFullBodyLayers(automatic, controlled, null)) {
                if (layer.automatic() != null) {
                    evaluateAutomaticLayer(layer.automatic(), false, false, false, false, false,
                            pausedHoldHands, environment, runtimeState, scratch);
                } else {
                    evaluateControllerLayer(layer.controlled(), false, false, false,
                            environment, runtimeState, scratch);
                }
            }
        }
        synthesizeMissingRightLadderArm(
                movementPose, automatic, environment, scratch);
        if (roulettePose != null) {
            // Official YSM owns player roulette audio. EFTLM bypasses the official
            // maid renderer, so the compat path owns maid roulette audio instead.
            boolean applied = evaluateProgram(roulettePose.program(),
                    roulettePose.localTime(), environment, runtimeState,
                    scratch.wholeModelPose, ApplyMode.FULL_BODY, 1.0F, false,
                    roulettePose.program().clip().name(), runtimeState != null
                            && runtimeState.rouletteSoundOutputEnabled, scratch);
            scratch.replaceEpicFightPose |= applied;
        } else if (passiveRouletteClip != null && passiveRouletteTime >= 0.0F) {
            evaluateProgram(passiveRouletteClip, passiveRouletteTime, environment,
                    runtimeState, authoredTarget, ApplyMode.OVERRIDE, 1.0F, false,
                    passiveRouletteClip.clip().name(), runtimeState != null
                            && runtimeState.rouletteSoundOutputEnabled, scratch);
        }
        evaluateParallelLayers(false, elapsed, controlled, environment, runtimeState, authoredTarget, scratch);
        // A disabled slot must not restore an old pose when it becomes visible again.
        scratch.scriptTransitions.keySet().retainAll(scratch.sampledScriptTransitions);
        scratch.builtinTransitions.keySet().retainAll(scratch.sampledBuiltinSlots);
        silenceUnusedBuiltinProviders(elapsed, environment, runtimeState, scratch);
        applyOfficialHeadTracking(customFullBodyPose, movementPose, itemSwitchPose,
                mountedPose, roulettePose, environment, scratch);
        composeVisibility(scratch, itemRenderPolicy.hiddenYsmItemRoots());
        composeAuxiliaryMatrices(scratch.parallelPose, scratch);
        composeAuxiliaryMatrices(scratch.wholeModelPose, scratch);
        composeAuxiliaryMatrices(scratch.heldItemPose, scratch);
        if (scratch.authoredPose != null) {
            composeAuxiliaryMatrices(scratch.authoredPose, scratch);
        }
        if (liveFullBodyPose && runtimeState != null) {
            runtimeState.fullBodyCompositeSnapshot.capture(scratch);
        }
        if (blendFullBodyToEpic) {
            FullBodyCompositeSnapshot source = fullBodyEnding.compositeSnapshot();
            scratch.fullBodyBlendSource = source.skinMatrices;
            scratch.fullBodyBlendWeight = fullBodyEnding.weight();
            // Keep a bone drawable while either endpoint is visible; its matrix scale
            // performs the actual transition without an early visibility pop.
            scratch.hiddenBones.retainAll(source.hiddenBones);
        }
    }

    private void evaluateAutomaticLayer(
            AutomaticAnimationSelector.ActiveClip active,
            boolean customFullBodyPose, boolean movementFullBody,
            boolean movementComposition, boolean itemSwitchFullBody,
            boolean equipmentFullBodyComposition,
            Set<InteractionHand> pausedHoldHands,
            ExpressionEngine.Environment environment, RuntimeState runtimeState,
            EvaluationScratch scratch) {
        String channel = scratch.automaticChannels.getOrDefault(active.name(), scriptChannel(active, null));
        if (controllerProgram.hasBuiltinController(channel)
                && !channel.equals(scratch.activeBuiltinChannel)) return;
        if (channel.equals(scratch.activeBuiltinChannel)) scratch.sampledBuiltinProviders.add(active.name());
        ClipProgram program = automaticClips.get(active.name());
        if (program == null) {
            return;
        }
        if (isPausedHoldClip(active.name(), pausedHoldHands)) {
            if (runtimeState != null) {
                runtimeState.environment.stopSoundScope(program.clip().name());
                runtimeState.lastLocalTime.remove(program.clip().name());
            }
            return;
        }
        if (active.restarted() && runtimeState != null) {
            runtimeState.environment.stopSoundScope(program.clip().name());
            runtimeState.lastLocalTime.remove(program.clip().name());
        }
        float localTime = movementFullBody
                ? movementTime(program, active.elapsed())
                : automaticTime(program, active.elapsed());
        AnimationConditionMatcher.ItemAction action =
                customHeldItems.clipAction(active.name());
        boolean continuedAuthoredClock = localTime < 0.0F
                && scratch.authoredPose != null
                && (channel.equals("player.main")
                || action == AnimationConditionMatcher.ItemAction.HOLD);
        if (continuedAuthoredClock) {
            // A native visual branch remains alive during an Epic Fight action.
            // An expired humanoid auxiliary clip must not be revived with it.
            localTime = channel.equals("player.main")
                    ? movementTime(program, active.elapsed())
                    : controllerTime(program, active.elapsed());
        }
        if (localTime < 0.0F) {
            return;
        }
        boolean mounted = scratch.frameMounted != null
                && isWholeModelMountedClip(active.name());
        boolean selectiveReplacement = !program.replacementIndices().isEmpty();
        boolean suppressedMovementHold = scratch.suppressHeldItemPose && movementComposition
                && !movementFullBody
                && action == AnimationConditionMatcher.ItemAction.HOLD;
        if (suppressedMovementHold && scratch.authoredPose == null) {
            return;
        }
        // Official YSM composes the complete matching hold layer after its movement,
        // mounted, or roulette base regardless of whether the item has replacement
        // geometry. Compose the complete HOLD body into the same hierarchy so an
        // ordinary Epic Fight item or custom prop keeps its model-authored hand seam.
        boolean movementHoldComposition = movementComposition && !movementFullBody
                && action == AnimationConditionMatcher.ItemAction.HOLD
                && !suppressedMovementHold;
        boolean poseOnlyMovementHold = movementHoldComposition
                && !selectiveReplacement;
        // Equipment and passenger conditions are authored after pre_parallel in official
        // YSM. When a full-body YSM pose owns the hierarchy, keep their writes in that
        // hierarchy so pre_parallel scale 0 does not survive a later scale 1 reveal.
        boolean equipmentComposition = equipmentFullBodyComposition
                && (isEquipmentConditionClip(active.name())
                || isPassengerConditionClip(active.name()));
        boolean wholeModel = mounted || customFullBodyPose || movementFullBody
                || movementHoldComposition || itemSwitchFullBody
                || equipmentComposition;
        boolean authoredOnlyHold = scratch.authoredPose != null
                && action == AnimationConditionMatcher.ItemAction.HOLD
                && (suppressedMovementHold || scratch.authoredOnlyHoldClips.contains(active.name()));
        BoneSelection selection = continuedAuthoredClock || authoredOnlyHold
                ? BoneSelection.AUTHORED_ONLY : BoneSelection.ALL;
        PoseScratch target = wholeModel ? scratch.wholeModelPose
                : selectiveReplacement ? scratch.heldItemPose
                : scratch.parallelPose;
        boolean captureActionPose = customFullBodyPose && runtimeState != null
                && (action == AnimationConditionMatcher.ItemAction.USE
                || action == AnimationConditionMatcher.ItemAction.SWING);
        PoseLayerSnapshot capture = captureActionPose
                ? runtimeState.fullBodyActionSnapshot : null;
        if (capture != null) {
            capture.reset();
        }
        boolean mirrorOrdinaryBowPose = (itemSwitchFullBody
                && scratch.mirrorOrdinaryMainhandBowSwitch
                && isOrdinaryMainhandBowHold(active.name()))
                || (movementHoldComposition
                && scratch.ladderItemsInHand.contains(InteractionHand.MAIN_HAND)
                && isOrdinaryMainhandBowHold(active.name()));
        PoseTransform transform = mirrorOrdinaryBowPose
                ? PoseTransform.MIRROR_X : PoseTransform.NONE;
        if (runtimeState != null && selection == BoneSelection.AUTHORED_ONLY) {
            runtimeState.silenceTimeline(program.clip().name(), localTime);
        }
        RuntimeState evaluationRuntimeState = poseOnlyMovementHold || authoredOnlyHold
                || continuedAuthoredClock
                ? null : runtimeState;
        boolean applied = evaluateProgram(program, localTime, environment,
                evaluationRuntimeState, target,
                wholeModel ? ApplyMode.FULL_BODY : ApplyMode.OVERRIDE,
                1.0F, false, program.clip().name(), true, scratch, capture,
                transform, selection);
        if (capture != null) {
            runtimeState.fullBodyActionSnapshotClip = applied
                    ? normalize(active.name()) : "";
        }
        scratch.replaceEpicFightPose |= (mounted || customFullBodyPose
                || movementFullBody || itemSwitchFullBody) && applied;
        if (customFullBodyPose) {
            // The selected state and draw/release clips form one authored hierarchy.
            // The matching hold clip is paused above, exactly as in official YSM.
            program.propReplacementIndices().forEach(index ->
                    scratch.suppressParallelDeltas[index] = true);
        } else if (!movementHoldComposition && !itemSwitchFullBody
                && selectiveReplacement && applied) {
            applyHeldAttachmentDescriptors(program, scratch);
        }
    }

    /** Last evaluated output of one official controller layer, before its ending fade. */
    private static final class PoseLayerSnapshot {
        private final float[][] positions;
        private final float[][] rotations;
        private final float[][] scales;
        private final boolean[] hasPosition;
        private final boolean[] hasRotation;
        private final boolean[] hasScale;
        private final float[][] visibilityScales;
        private final boolean[] hasVisibilityScale;

        private PoseLayerSnapshot(int auxiliaryCount, int visibilityCount) {
            positions = new float[auxiliaryCount][3];
            rotations = new float[auxiliaryCount][3];
            scales = new float[auxiliaryCount][3];
            hasPosition = new boolean[auxiliaryCount];
            hasRotation = new boolean[auxiliaryCount];
            hasScale = new boolean[auxiliaryCount];
            visibilityScales = new float[visibilityCount][3];
            hasVisibilityScale = new boolean[visibilityCount];
            reset();
        }

        private void reset() {
            Arrays.fill(hasPosition, false);
            Arrays.fill(hasRotation, false);
            Arrays.fill(hasScale, false);
            Arrays.fill(hasVisibilityScale, false);
            for (float[] scale : scales) {
                Arrays.fill(scale, 1.0F);
            }
            for (float[] scale : visibilityScales) {
                Arrays.fill(scale, 1.0F);
            }
        }

        private void capturePosition(int index, float[] value) {
            System.arraycopy(value, 0, positions[index], 0, 3);
            hasPosition[index] = true;
        }

        private void captureRotation(int index, float[] value) {
            System.arraycopy(value, 0, rotations[index], 0, 3);
            hasRotation[index] = true;
        }

        private void captureScale(int index, float[] value) {
            System.arraycopy(value, 0, scales[index], 0, 3);
            hasScale[index] = true;
        }

        private void captureVisibilityScale(int index, float[] value) {
            System.arraycopy(value, 0, visibilityScales[index], 0, 3);
            hasVisibilityScale[index] = true;
        }

        private PoseLayerSnapshot copy() {
            PoseLayerSnapshot result = new PoseLayerSnapshot(
                    positions.length, visibilityScales.length);
            for (int index = 0; index < positions.length; index++) {
                if (hasPosition[index]) {
                    result.capturePosition(index, positions[index]);
                }
                if (hasRotation[index]) {
                    result.captureRotation(index, rotations[index]);
                }
                if (hasScale[index]) {
                    result.captureScale(index, scales[index]);
                }
            }
            for (int index = 0; index < visibilityScales.length; index++) {
                if (hasVisibilityScale[index]) {
                    result.captureVisibilityScale(index, visibilityScales[index]);
                }
            }
            return result;
        }
    }

    /**
     * Complete private-bone skin produced by the last full-body YSM frame. The snapshot is
     * immutable after publication so the final controller ending can blend it toward the live
     * Epic Fight pose without evaluating Molang a second time.
     */
    private static final class FullBodyCompositeSnapshot {
        private final OpenMatrix4f[] skinMatrices;
        private Set<String> hiddenBones = Set.of();
        private boolean valid;

        private FullBodyCompositeSnapshot(int auxiliaryCount) {
            skinMatrices = openMatrices(auxiliaryCount);
        }

        private void capture(EvaluationScratch scratch) {
            for (int index = 0; index < skinMatrices.length; index++) {
                OpenMatrix4f target = skinMatrices[index];
                target.setIdentity();
                if (!scratch.suppressParallelDeltas[index]) {
                    target.mulBack(scratch.parallelPose.output[index]);
                }
                target.mulFront(scratch.wholeModelPose.output[index]);
            }
            hiddenBones = Set.copyOf(scratch.hiddenView);
            valid = true;
        }

        @Nullable
        private FullBodyCompositeSnapshot copyIfValid() {
            if (!valid) {
                return null;
            }
            FullBodyCompositeSnapshot copy = new FullBodyCompositeSnapshot(
                    skinMatrices.length);
            for (int index = 0; index < skinMatrices.length; index++) {
                copy.skinMatrices[index].load(skinMatrices[index]);
            }
            copy.hiddenBones = hiddenBones;
            copy.valid = true;
            return copy;
        }

        private void reset() {
            hiddenBones = Set.of();
            valid = false;
        }
    }

    /** One managed slot is rendered in-place, including its ordinary provider. */
    private void evaluateBuiltinSlot(AnimationControllerProgram.BuiltinSlot slot, boolean shortestPath,
            ExpressionEngine.Environment environment, RuntimeState runtime,
            EvaluationScratch scratch) {
        String channel = channelKey(slot.controllerName());
        boolean movement = scratch.frameMovement != null;
        boolean itemSwitch = scratch.frameItemSwitch != null;
        boolean mounted = scratch.frameMounted != null;
        boolean roulette = scratch.frameRoulette != null;
        boolean fullBodyComposition = movement || mounted || roulette;
        boolean fullBodyHierarchy = scratch.frameCustomFullBody
                || fullBodyComposition || itemSwitch;
        int policy = (scratch.frameCustomFullBody ? 1 : 0) | (movement ? 2 : 0)
                | (itemSwitch ? 4 : 0) | (scratch.mirrorOrdinaryMainhandBowSwitch ? 8 : 0)
                | (scratch.suppressHeldItemPose ? 16 : 0) | (scratch.naturalLadderPose ? 32 : 0)
                | (mounted ? 64 : 0) | (roulette ? 128 : 0);
        BuiltinPoseTransition transition = scratch.builtinTransitions.get(channel);
        if (transition == null || transition.policy != policy) {
            transition = new BuiltinPoseTransition(scratch, policy);
            scratch.builtinTransitions.put(channel, transition);
        }
        scratch.sampledBuiltinSlots.add(channel);
        transition.begin(slot, shortestPath, scratch);
        scratch.activeBuiltinChannel = channel;
        scratch.activeBuiltinTransition = transition;
        try {
            if (!fullBodyHierarchy) {
                // The normal HOLD provider supplies attachment descriptors as well as
                // pose. Keep that metadata when JSON replaces its pose, without
                // evaluating any suppressed native expression or event.
                for (AutomaticAnimationSelector.ActiveClip active : scratch.builtinProviders) {
                    if (!scratch.automaticChannels.getOrDefault(active.name(), scriptChannel(active, null))
                            .equals(channel)) continue;
                    ClipProgram provider = automaticClips.get(active.name());
                    if (provider != null) applyHeldAttachmentDescriptors(provider, scratch);
                }
            }
            if (!slot.builtin()) {
                for (AnimationControllerProgram.ActiveAnimation active : slot.animations()) {
                    evaluateControllerLayer(active, scratch.frameCustomFullBody,
                            fullBodyComposition && isMovementMainController(channel),
                            itemSwitch && isItemSwitchController(channel, scratch.frameItemSwitch.hands()),
                            environment, runtime, scratch);
                }
            } else {
                Map.Entry<String, MolangScriptRuntime.Output> scriptEntry = scratch.scriptOutputs.entrySet().stream()
                        .filter(entry -> channelKey(entry.getKey()).equals(channel))
                        .findFirst().orElse(null);
                MolangScriptRuntime.Output script = scriptEntry == null ? null : scriptEntry.getValue();
                if (script != null && script.overridden()) {
                    ClipProgram program = scriptClips.get(script.name());
                    if (program != null) {
                        String key = "script/" + scriptEntry.getKey() + '/' + script.generation();
                        scratch.sampledBuiltinProviders.add(key);
                        if (channel.contains("parallel")) {
                            evaluateProgram(program, (float) script.elapsed(), environment, runtime,
                                    fullBodyHierarchy
                                            ? scratch.wholeModelPose : scratch.parallelPose,
                                    ApplyMode.PARALLEL, script.weight(), false, key, true, scratch);
                        } else {
                            evaluateControllerLayer(new AnimationControllerProgram.ActiveAnimation(
                                            slot.controllerName(), key, script.name(), script.elapsed(),
                                            script.weight(), false, Map.of()), scratch.frameCustomFullBody,
                                    fullBodyComposition && isMovementMainController(channel),
                                    itemSwitch && isItemSwitchController(channel, scratch.frameItemSwitch.hands()),
                                    environment, runtime, scratch);
                        }
                    }
                } else if (channel.contains("parallel")) {
                    for (ClipProgram program : parallelClips) {
                        if (!channelKey("player." + program.clip().name()).equals(channel)) continue;
                        scratch.sampledBuiltinProviders.add(program.clip().name());
                        evaluateProgram(program, localTime(program, scratch.frameElapsed), environment, runtime,
                                fullBodyHierarchy
                                        ? scratch.wholeModelPose : scratch.parallelPose,
                                ApplyMode.PARALLEL, scratch);
                    }
                } else {
                    AutomaticAnimationSelector.ActiveClip baseMain = roulette
                            ? scratch.frameRoulette.main()
                            : mounted ? scratch.frameMounted.main() : null;
                    for (AutomaticAnimationSelector.ActiveClip active : scratch.builtinProviders) {
                        if (!scratch.automaticChannels.getOrDefault(active.name(), scriptChannel(active, null))
                                .equals(channel)) continue;
                        boolean main = channel.equals("player.main");
                        boolean switchMain = itemSwitch && active.name().equals(scratch.frameItemSwitch.main().name());
                        boolean baseFullBodyMain = movement && main || switchMain
                                || (mounted || roulette)
                                && (main && baseMain != null && active.name().equals(baseMain.name())
                                || isWholeModelMountedClip(active.name()));
                        InteractionHand hand = holdHand(active.name());
                        boolean switchHold = itemSwitch && hand != null && scratch.frameItemSwitch.hands().contains(hand);
                        evaluateAutomaticLayer(active, scratch.frameCustomFullBody,
                                baseFullBodyMain, fullBodyComposition,
                                switchMain || switchHold, fullBodyComposition || itemSwitch,
                                scratch.framePausedHands, environment, runtime, scratch);
                    }
                }
                if (channel.equals("player.main")) {
                    synthesizeMissingRightLadderArm(scratch.frameMovement,
                            scratch.builtinProviders, environment, scratch);
                }
            }
        } finally {
            scratch.activeBuiltinTransition = null;
            scratch.activeBuiltinChannel = "";
        }
        transition.apply(scratch);
    }

    /** Hidden native providers keep their clocks, but never catch up old events on return. */
    private void silenceUnusedBuiltinProviders(double elapsed, ExpressionEngine.Environment environment,
            @Nullable RuntimeState runtime, EvaluationScratch scratch) {
        if (runtime == null || !controllerProgram.hasBuiltinControllers()) return;
        for (AutomaticAnimationSelector.ActiveClip active : scratch.builtinProviders) {
            String channel = scratch.automaticChannels.getOrDefault(active.name(), scriptChannel(active, null));
            ClipProgram program = automaticClips.get(active.name());
            if (program != null && controllerProgram.hasBuiltinController(channel)
                    && !scratch.sampledBuiltinProviders.contains(active.name())) {
                runtime.silenceTimeline(active.name(), channel.equals("player.main")
                        ? movementTime(program, active.elapsed()) : automaticTime(program, active.elapsed()));
            }
        }
        for (ClipProgram program : parallelClips) {
            if (controllerProgram.hasBuiltinController("player." + program.clip().name())
                    && !scratch.sampledBuiltinProviders.contains(program.clip().name())) {
                runtime.silenceTimeline(program.clip().name(), localTime(program, elapsed));
            }
        }
    }

    private static void applyHeldAttachmentDescriptors(ClipProgram program, EvaluationScratch scratch) {
        program.replacementIndices().forEach(index -> {
            scratch.replaceEpicFightAnchors[index] = true;
            HeldAttachment attachment = program.heldAttachments().get(index);
            if (attachment != null) {
                scratch.heldItemAnchorJoints[index] = attachment.anchorJoint();
                scratch.heldItemRelativePaths[index] = attachment.relativePath();
                scratch.heldItemBindRebases[index] = attachment.bindRebase();
            }
        });
        program.propReplacementIndices().forEach(index -> scratch.suppressParallelDeltas[index] = true);
    }

    private void evaluateControllerLayer(
            AnimationControllerProgram.ActiveAnimation active,
            boolean customFullBodyPose, boolean movementFullBody,
            boolean itemSwitchFullBody,
            ExpressionEngine.Environment environment, RuntimeState runtimeState,
            EvaluationScratch scratch) {
        evaluateControllerLayer(active, customFullBodyPose, movementFullBody, itemSwitchFullBody,
                environment, runtimeState, scratch,
                scratch.frameAuthoredTarget == null
                        ? scratch.parallelPose : scratch.frameAuthoredTarget);
    }

    private void evaluateControllerLayer(
            AnimationControllerProgram.ActiveAnimation active,
            boolean customFullBodyPose, boolean movementFullBody,
            boolean itemSwitchFullBody,
            ExpressionEngine.Environment environment, RuntimeState runtimeState,
            EvaluationScratch scratch, PoseScratch parallelTarget) {
        if (active.builtinSlot() != null) {
            if (!ControllerOrder.parallel(active.controllerName())) {
                evaluateBuiltinSlot(active.builtinSlot(), active.blendViaShortestPath(), environment, runtimeState, scratch);
            }
            return;
        }
        if (controllerProgram.hasBuiltinController(active.controllerName())
                && !channelKey(active.controllerName()).equals(scratch.activeBuiltinChannel)) return;
        if (active.instanceKey().startsWith("script/") && ControllerOrder.parallel(active.controllerName())) return;
        boolean fullBodyComposition = scratch.frameMovement != null
                || scratch.frameMounted != null || scratch.frameRoulette != null;
        boolean officialHoldSlot = !ControllerOrder.dynamic(active.controllerName())
                && !holdControllerHands(active.controllerName()).isEmpty();
        boolean suppressedMovementHold = scratch.suppressHeldItemPose
                && fullBodyComposition && officialHoldSlot;
        ClipProgram program = active.instanceKey().startsWith("script/")
                ? scriptClips.get(active.name()) : controllerClips.get(active.name());
        if (suppressedMovementHold && (scratch.authoredPose == null || program == null)) {
            if (runtimeState != null && program != null) {
                runtimeState.silenceTimeline(active.instanceKey(), active.instanceKey().startsWith("script/")
                        ? (float) active.elapsed() : controllerTime(program, active.elapsed()));
            }
            return;
        }
        boolean officialFullBodySlot = !customFullBodyPose && !ControllerOrder.dynamic(active.controllerName())
                && ((fullBodyComposition && officialHoldSlot && !suppressedMovementHold)
                || ((fullBodyComposition || itemSwitchFullBody)
                && isOfficialRideOrArmorController(active.controllerName())));
        if (program == null) {
            if (active.instanceKey().startsWith("script/") && active.name().isEmpty()) {
                boolean wholeModel = movementFullBody || itemSwitchFullBody || officialFullBodySlot;
                boolean applied = applyEmptyScriptTransition(active.instanceKey(),
                        customFullBodyPose || wholeModel ? scratch.wholeModelPose : parallelTarget,
                        wholeModel ? ApplyMode.FULL_BODY : ApplyMode.OVERRIDE, scratch);
                scratch.replaceEpicFightPose |= (movementFullBody || itemSwitchFullBody
                        || slot(normalize(active.controllerName()), "vehicle")) && applied;
            }
            return;
        }
        boolean customControllerFullBody = customFullBodyPose
                && !program.replacementIndices().isEmpty();
        boolean wholeModel = movementFullBody || customControllerFullBody
                || itemSwitchFullBody || officialFullBodySlot;
        boolean heldItemController = !customFullBodyPose && !wholeModel
                && program.replacementIndices().stream()
                .anyMatch(index -> scratch.replaceEpicFightAnchors[index]);
        boolean authoredOnlyHold = scratch.authoredPose != null
                && (suppressedMovementHold || scratch.authoredOnlyControllerOutputs.contains(
                channelKey(active.controllerName())));
        boolean poseOnlyHoldController = fullBodyComposition && !customFullBodyPose
                && !itemSwitchFullBody && officialHoldSlot
                && !suppressedMovementHold && program.replacementIndices().isEmpty();
        ExpressionEngine.Environment controllerEnvironment = active.stateVariables().isEmpty()
                ? environment : new ControllerVariableEnvironment(
                environment, active.stateVariables());
        PoseTransform transform = ((itemSwitchFullBody
                && scratch.mirrorOrdinaryMainhandBowSwitch)
                || (fullBodyComposition && officialHoldSlot && !suppressedMovementHold
                && scratch.ladderItemsInHand.contains(InteractionHand.MAIN_HAND)))
                && isOrdinaryMainhandBowHold(program.clip().name())
                ? PoseTransform.MIRROR_X : PoseTransform.NONE;
        float localTime = active.instanceKey().startsWith("script/")
                ? (float) active.elapsed() : controllerTime(program, active.elapsed());
        if (runtimeState != null && authoredOnlyHold) {
            runtimeState.silenceTimeline(active.instanceKey(), localTime);
        }
        RuntimeState evaluationRuntimeState = authoredOnlyHold || poseOnlyHoldController
                ? null : runtimeState;
        boolean applied = evaluateProgram(
                program, localTime,
                controllerEnvironment, evaluationRuntimeState,
                customFullBodyPose || wholeModel
                        ? scratch.wholeModelPose
                        : heldItemController ? scratch.heldItemPose
                        : parallelTarget,
                wholeModel ? ApplyMode.FULL_BODY : ApplyMode.OVERRIDE,
                active.weight(), active.blendViaShortestPath(),
                active.instanceKey(), true, scratch, null, transform,
                authoredOnlyHold ? BoneSelection.AUTHORED_ONLY : BoneSelection.ALL);
        scratch.replaceEpicFightPose |= (movementFullBody || customControllerFullBody
                || itemSwitchFullBody
                || officialFullBodySlot && slot(normalize(active.controllerName()), "vehicle"))
                && applied;
    }

    private static List<PoseLayer> orderedFullBodyLayers(
            List<AutomaticAnimationSelector.ActiveClip> automatic,
            List<AnimationControllerProgram.ActiveAnimation> controlled,
            @Nullable FullBodyEnding ending) {
        List<PoseLayer> result = new ArrayList<>(automatic.size()
                + controlled.size() + (ending == null ? 0 : 1));
        int order = 0;
        for (AutomaticAnimationSelector.ActiveClip active : automatic) {
            result.add(new PoseLayer(automaticStage(active.name()), order++,
                    active, null, null));
        }
        if (ending != null) {
            // The official use controller is later than the swing controller. During
            // its three-tick ending transition it therefore blends the last draw pose
            // over the newly-started release pose, then yields completely to release.
            result.add(new PoseLayer(automaticStage(ending.active().name()), order++,
                    null, null, ending));
        }
        for (AnimationControllerProgram.ActiveAnimation active : controlled) {
            if (ControllerOrder.parallel(active.controllerName())) continue;
            result.add(new PoseLayer(controllerStage(active.controllerName()), order++,
                    null, active, null));
        }
        result.sort(Comparator.comparingInt(PoseLayer::stage)
                .thenComparing(layer -> layer.controlled() == null ? ""
                        : layer.controlled().controllerName())
                .thenComparingInt(PoseLayer::order));
        return result;
    }

    private void evaluateEndingFullBodyLayer(
            @Nullable FullBodyEnding ending,
            ExpressionEngine.Environment environment,
            EvaluationScratch scratch) {
        if (ending == null || ending.weight() <= EPSILON) {
            return;
        }
        ClipProgram program = automaticClips.get(ending.active().name());
        if (program == null) {
            return;
        }
        if (ending.snapshot() != null) {
            boolean applied = applyEndingSnapshot(
                    ending.snapshot(), ending.weight(), scratch.wholeModelPose, scratch);
            scratch.replaceEpicFightPose |= applied;
            program.propReplacementIndices().forEach(index ->
                    scratch.suppressParallelDeltas[index] = true);
            return;
        }
        float localTime = automaticTime(program, ending.active().elapsed());
        if (localTime < 0.0F) {
            return;
        }
        boolean applied = evaluateProgram(program, localTime, environment,
                null, scratch.wholeModelPose, ApplyMode.FULL_BODY,
                ending.weight(), true, program.clip().name() + ":ending",
                false, scratch);
        scratch.replaceEpicFightPose |= applied;
        program.propReplacementIndices().forEach(index ->
                scratch.suppressParallelDeltas[index] = true);
    }

    private static boolean applyEndingSnapshot(PoseLayerSnapshot snapshot, float weight,
                                               PoseScratch pose,
                                               EvaluationScratch scratch) {
        boolean applied = false;
        for (int index = 0; index < snapshot.positions.length; index++) {
            if (snapshot.hasRotation[index]) {
                applied = true;
                for (int axis = 0; axis < 3; axis++) {
                    float current = pose.hasRotation[index]
                            ? pose.rotations[index][axis] : 0.0F;
                    float difference = shortestRadians(
                            snapshot.rotations[index][axis] - current);
                    pose.rotations[index][axis] = current + difference * weight;
                }
                pose.hasRotation[index] = true;
            }
            if (snapshot.hasPosition[index]) {
                applied = true;
                for (int axis = 0; axis < 3; axis++) {
                    float current = pose.hasPosition[index]
                            ? pose.positions[index][axis] : 0.0F;
                    pose.positions[index][axis] = current
                            + (snapshot.positions[index][axis] - current) * weight;
                }
                pose.hasPosition[index] = true;
            }
            if (snapshot.hasScale[index]) {
                applied = true;
                for (int axis = 0; axis < 3; axis++) {
                    float current = pose.hasScale[index]
                            ? pose.scales[index][axis] : 1.0F;
                    pose.scales[index][axis] = current
                            + (snapshot.scales[index][axis] - current) * weight;
                }
                pose.hasScale[index] = true;
            }
        }
        for (int index = 0; index < snapshot.visibilityScales.length; index++) {
            if (!snapshot.hasVisibilityScale[index]) {
                continue;
            }
            for (int axis = 0; axis < 3; axis++) {
                float current = scratch.hasVisibilityScale[index]
                        ? scratch.visibilityScales[index][axis] : 1.0F;
                scratch.visibilityScales[index][axis] = current
                        + (snapshot.visibilityScales[index][axis] - current) * weight;
            }
            scratch.hasVisibilityScale[index] = true;
        }
        return applied;
    }

    private static int automaticStage(String clipName) {
        String name = normalize(clipName);
        if (name.startsWith("hold_mainhand") || name.startsWith("hold_offhand")) {
            return 25;
        }
        if (name.startsWith("swing")) {
            return 40;
        }
        if (name.startsWith("use_mainhand") || name.startsWith("use_offhand")) {
            return 55;
        }
        if (name.startsWith("passenger")) {
            return 65;
        }
        if (isEquipmentConditionClip(name) || name.startsWith("vehicle")) {
            return 70;
        }
        return 10;
    }

    /**
     * Mirrors only missing right-arm controls; roots, props, and the left arm are
     * untouched. Natural mode needs both climbing arms. With natural mode disabled,
     * the same fallback is required when an ordinary main-hand bow occupies the left
     * arm and therefore leaves the otherwise unauthored right arm free to climb.
     */
    private void synthesizeMissingRightLadderArm(
            @Nullable MovementPose movementPose,
            List<AutomaticAnimationSelector.ActiveClip> automatic,
            ExpressionEngine.Environment environment,
            EvaluationScratch scratch) {
        if (controllerProgram.hasBuiltinController("player.main")
                && !scratch.activeBuiltinChannel.equals("player.main")) return;
        if (movementPose == null) {
            return;
        }
        ClipProgram program = automaticProgram(movementPose.active().name());
        if (program == null || !program.authoredLeftArmPose()
                || program.authoredRightArmPose()) {
            return;
        }
        boolean freeRightArmNeedsFallback = scratch.naturalLadderPose
                || (scratch.ladderItemsInHand.contains(InteractionHand.MAIN_HAND)
                && automatic.stream().anyMatch(active ->
                isOrdinaryMainhandBowHold(active.name())));
        if (!freeRightArmNeedsFallback) {
            return;
        }
        float localTime = movementTime(program, movementPose.active().elapsed());
        if (localTime < 0.0F) {
            return;
        }
        MolangScriptRuntime.Output scriptMain = scratch.scriptOutputs.get("player.main");
        float outputWeight = scriptMain != null && scriptMain.transition() != null
                && scriptMain.name().equals(program.clip().name()) ? scriptMain.weight() : 1.0F;
        evaluateProgram(program, localTime, environment, null,
                scratch.wholeModelPose, ApplyMode.FULL_BODY,
                outputWeight, false, program.clip().name() + ":natural_right_arm",
                false, scratch, null, PoseTransform.MIRROR_X,
                BoneSelection.LEFT_ARM_CONTROLS);
    }

    /**
     * Official YSM adds the camera pitch and yaw to the exact terminal {@code Head}
     * after every authored animation layer, without changing its Z rotation. Crawl
     * clips rely on that final addition: their MHead/Head query pair cancels or retains
     * pitch according to the model's later HOLD layers, while the Head yaw term cancels
     * the apparent roll created below the quarter-turned crawl root. Reproduce the full
     * official post layer for crawl and custom full-body actions. Bow clips also rely
     * on the terminal yaw cancellation under an authored Z rotation. Other configured
     * movements retain the established compatibility behavior and receive only a
     * camera axis absent from their authored head-control chain. Final ownership fades
     * already hold the post layer in their composite snapshot, so they do not count as
     * live custom full-body poses here.
     */
    private void applyOfficialHeadTracking(
            boolean customFullBodyPose,
            @Nullable MovementPose movementPose,
            @Nullable ItemSwitchPose itemSwitchPose,
            @Nullable MountedPose mountedPose,
            @Nullable RoulettePose roulettePose,
            ExpressionEngine.Environment environment,
            EvaluationScratch scratch) {
        if (!scratch.replaceEpicFightPose || headAuxiliaryIndex < 0
                || !customFullBodyPose && movementPose == null
                && itemSwitchPose == null && mountedPose == null
                && roulettePose == null) {
            return;
        }
        PoseScratch pose = scratch.wholeModelPose;
        MovementAnimationType movement = movementPose != null ? movementPose.movement()
                : itemSwitchPose != null ? itemSwitchPose.movement() : null;
        boolean completeOfficialPost = customFullBodyPose
                || movementPose != null && movementPose.modAnimation() != null
                || mountedPose != null
                || roulettePose != null
                || itemSwitchPose != null && movement == null
                || usesCompleteOfficialHeadPost(movement);
        boolean applyPitch = completeOfficialPost
                || (movement != null && tracksCameraPitchDuringMovement(movement)
                && !scratch.authoredHeadPitch);
        boolean applyYaw = completeOfficialPost
                || (movement != null && tracksCameraYawDuringMovement(movement)
                && !scratch.authoredHeadYaw);
        if (applyPitch) {
            pose.rotations[headAuxiliaryIndex][0] += radians(finite(
                    environment.readQuery(HEAD_PITCH_QUERY), 0.0F));
        }
        if (applyYaw) {
            pose.rotations[headAuxiliaryIndex][1] += radians(finite(
                    environment.readQuery(HEAD_YAW_QUERY), 0.0F));
        }
        if (applyPitch || applyYaw) {
            pose.hasRotation[headAuxiliaryIndex] = true;
        }
    }

    private static boolean usesCompleteOfficialHeadPost(
            MovementAnimationType movement) {
        return movement == MovementAnimationType.CRAWL_IDLE
                || movement == MovementAnimationType.CRAWL_MOVE;
    }

    private static boolean tracksCameraPitchDuringMovement(
            MovementAnimationType movement) {
        return switch (movement) {
            case WALK, RUN, SNEAK_IDLE, SNEAK_MOVE, JUMP,
                    CREATIVE_FLIGHT, ELYTRA_FLIGHT,
                    LADDER_IDLE, LADDER_UP, LADDER_DOWN -> true;
            default -> false;
        };
    }

    private static boolean tracksCameraYawDuringMovement(
            MovementAnimationType movement) {
        return switch (movement) {
            case WALK, RUN, SNEAK_IDLE, SNEAK_MOVE, JUMP,
                    CREATIVE_FLIGHT, ELYTRA_FLIGHT -> true;
            default -> false;
        };
    }

    private static boolean isEquipmentConditionClip(String clipName) {
        if (clipName == null || clipName.isEmpty()) {
            return false;
        }
        String name = normalize(clipName);
        return hasConditionRoot(name, "head")
                || hasConditionRoot(name, "chest")
                || hasConditionRoot(name, "legs")
                || hasConditionRoot(name, "feet");
    }

    private static boolean isPassengerConditionClip(String clipName) {
        if (clipName == null || clipName.isEmpty()) {
            return false;
        }
        return hasConditionRoot(normalize(clipName), "passenger");
    }

    private static boolean isOfficialRideOrArmorController(String controllerName) {
        String name = normalize(controllerName);
        return slot(name, "vehicle") || slot(name, "passenger")
                || slot(name, "armor_head") || slot(name, "armor_chest")
                || slot(name, "armor_legs") || slot(name, "armor_feet");
    }

    private static boolean hasConditionRoot(String name, String root) {
        if (!name.startsWith(root) || name.length() <= root.length()) {
            return false;
        }
        char separator = name.charAt(root.length());
        return separator == ':' || separator == '$' || separator == '#';
    }

    private static int controllerStage(String controllerName) {
        return ControllerOrder.stage(controllerName);
    }

    /** Controllers that official YSM composes directly around its locomotion clip. */
    private static boolean isMovementMainController(String controllerName) {
        String name = normalize(controllerName);
        return slot(name, "pre_main") || slot(name, "main")
                || slot(name, "post_main");
    }

    /**
     * Direct HOLD playback owns the item-change clock, matching official YSM's
     * per-hand provider reset. Bedrock pre/HOLD/post-HOLD controllers keep their own
     * persistent state, but join the same temporary full-body hierarchy while their
     * resolved hand display is enabled.
     */
    private static boolean isItemSwitchController(
            String controllerName, Set<InteractionHand> enabledHands) {
        if (isMovementMainController(controllerName)) {
            return true;
        }
        return holdControllerHands(controllerName).stream()
                .anyMatch(enabledHands::contains);
    }

    /** Official pre/HOLD/post-HOLD controller slots associated with each hand. */
    private static Set<InteractionHand> holdControllerHands(String controllerName) {
        String name = normalize(controllerName);
        if (slot(name, "hold_mainhand")) {
            return Set.of(InteractionHand.MAIN_HAND);
        }
        if (slot(name, "hold_offhand")) {
            return Set.of(InteractionHand.OFF_HAND);
        }
        if (slot(name, "post_hold")) {
            return Set.of(InteractionHand.MAIN_HAND);
        }
        return slot(name, "pre_hold")
                ? Set.of(InteractionHand.MAIN_HAND, InteractionHand.OFF_HAND) : Set.of();
    }

    private static boolean slot(String controllerName, String slot) {
        return ControllerOrder.slot(controllerName, slot);
    }

    private Set<InteractionHand> customFullBodyHands(
            List<AutomaticAnimationSelector.ActiveClip> automatic) {
        LinkedHashSet<InteractionHand> result = new LinkedHashSet<>();
        for (AutomaticAnimationSelector.ActiveClip active : automatic) {
            ClipProgram program = automaticClips.get(active.name());
            if (program == null || !customHeldItems.replacesBodyPose(active.name())
                    || automaticTime(program, active.elapsed()) < 0.0F) {
                continue;
            }
            InteractionHand hand = customHeldItems.replacementHand(active.name());
            if (hand != null) {
                result.add(hand);
            }
        }
        return Set.copyOf(result);
    }

    /** Enabled replacement hands whose authored geometry is active on this frame. */
    private Set<InteractionHand> ysmActiveReplacementHands(LivingEntity entity) {
        LinkedHashSet<InteractionHand> result = new LinkedHashSet<>();
        for (InteractionHand hand : InteractionHand.values()) {
            if (ClientHeldItemModelPreferences.usesYsm(entity, modelId, hand)
                    && customHeldItems.replaces(entity, hand)) {
                result.add(hand);
            }
        }
        return Set.copyOf(result);
    }

    /**
     * A model-authored replacement and its switch pose share the held-item model
     * preference. When Epic Fight keeps the ordinary item, the independent switch-
     * animation preference owns only the temporary official YSM body/locator pose.
     */
    private Set<InteractionHand> ysmHeldItemAnimationHands(LivingEntity entity) {
        LinkedHashSet<InteractionHand> result = new LinkedHashSet<>();
        for (InteractionHand hand : InteractionHand.values()) {
            boolean customReplacement =
                    customHeldItems.replacesHeldItemAtRest(entity, hand);
            boolean enabled = usesResolvedItemSwitchAnimation(
                    customReplacement,
                    ClientHeldItemModelPreferences.usesYsm(
                            entity, modelId, hand),
                    ClientHeldItemModelPreferences
                            .usesYsmSwitchAnimation(entity, modelId, hand));
            if (enabled) {
                result.add(hand);
            }
        }
        return Set.copyOf(result);
    }

    /**
     * Keeps the two user policies independent. A model-authored replacement and
     * its pose are one feature; an ordinary Epic Fight item can opt into only the
     * model's body/locator switch animation through the separate policy.
     */
    static boolean usesResolvedItemSwitchAnimation(
            boolean modelAuthoredReplacement,
            boolean ysmHeldItemModelEnabled,
            boolean ordinaryItemSwitchAnimationEnabled) {
        return modelAuthoredReplacement
                ? ysmHeldItemModelEnabled : ordinaryItemSwitchAnimationEnabled;
    }

    /**
     * Epic Fight renders an ordinary main-hand bow in its left Tool joint. Only a
     * HOLD clip without model-authored replacement roots enters this mirrored path;
     * custom YSM bows intentionally keep their established right-hand rendering.
     */
    private boolean isOrdinaryMainhandBowHold(String clipName) {
        String normalized = normalize(clipName);
        return (normalized.equals("hold_mainhand:bow")
                || normalized.equals("hold_mainhand$minecraft:bow"))
                && customHeldItems.replacementRoots(normalized).isEmpty();
    }

    @Nullable
    ItemSwitchPose updateItemSwitchPose(
            List<AutomaticAnimationSelector.ActiveClip> automatic,
            @Nullable AutomaticAnimationSelector.ActiveClip main,
            @Nullable MovementAnimationType movement,
            Set<InteractionHand> enabledHands, double now, boolean blocked,
            ItemSwitchState state) {
        LinkedHashSet<InteractionHand> restarted = new LinkedHashSet<>();
        for (AutomaticAnimationSelector.ActiveClip active : automatic) {
            InteractionHand hand = holdHand(active.name());
            if (hand != null && active.restarted()) {
                restarted.add(hand);
            }
        }
        observeItemSwitchEdges(automatic, restarted, now, blocked, state);
        return updateItemSwitchPose(automatic, List.of(), main, movement,
                enabledHands, now, blocked, state);
    }

    void observeItemSwitchEdges(
            List<AutomaticAnimationSelector.ActiveClip> automatic,
            Set<InteractionHand> changedHands, double now, boolean blocked,
            ItemSwitchState state) {
        if (blocked) {
            state.playbacks.clear();
            state.pending.clear();
            state.exitOwnershipUntil.clear();
            return;
        }
        EnumMap<InteractionHand, AutomaticAnimationSelector.ActiveClip> holds =
                new EnumMap<>(InteractionHand.class);
        for (AutomaticAnimationSelector.ActiveClip active : automatic) {
            InteractionHand hand = holdHand(active.name());
            if (hand != null) {
                holds.put(hand, active);
            }
        }
        for (InteractionHand hand : changedHands) {
            long generation = ++state.sequence;
            state.exitOwnershipUntil.remove(hand);
            state.pending.put(hand, new PendingItemSwitch(
                    now, now + ITEM_SWITCH_CONTROLLER_PENDING_SECONDS,
                    generation));
            AutomaticAnimationSelector.ActiveClip active = holds.get(hand);
            ClipProgram program = active == null ? null
                    : automaticClips.get(normalize(active.name()));
            if (program == null || program.itemSwitchDuration() <= EPSILON) {
                // Keep the edge pending even when the direct provider is absent or
                // only affects a non-major locator. A HOLD controller may own the
                // authored full-body transition on the following render frame.
                state.playbacks.remove(hand);
                continue;
            }
            double startedAt = now - Math.max(0.0D, active.elapsed());
            state.playbacks.put(hand, new ItemSwitchPlayback(
                    startedAt, startedAt + program.itemSwitchDuration(), generation));
        }
    }

    @Nullable
    ItemSwitchPose updateItemSwitchPose(
            List<AutomaticAnimationSelector.ActiveClip> automatic,
            List<AnimationControllerProgram.ActiveAnimation> observedControllers,
            @Nullable AutomaticAnimationSelector.ActiveClip main,
            @Nullable MovementAnimationType movement,
            Set<InteractionHand> enabledHands, double now, boolean blocked,
            ItemSwitchState state) {
        Set<String> currentControllerKeys = controllerProgram.activeKeys(
                observedControllers);
        Set<String> previousControllerKeys = state.activeControllerKeys;
        state.activeControllerKeys = currentControllerKeys;
        if (blocked || main == null) {
            // Epic Fight actions and other complete-pose owners cancel, rather than
            // suspend, an equip transition. A later item change creates a new one.
            state.playbacks.clear();
            state.pending.clear();
            state.exitOwnershipUntil.clear();
            return null;
        }

        LinkedHashSet<InteractionHand> controllerResolvedHands = new LinkedHashSet<>();
        for (AnimationControllerProgram.ActiveAnimation active : observedControllers) {
            if (previousControllerKeys.contains(active.instanceKey())) {
                continue;
            }
            float duration = controllerItemSwitchDuration(active);
            if (duration <= EPSILON) {
                continue;
            }
            for (InteractionHand hand : holdControllerHands(active.controllerName())) {
                PendingItemSwitch edge = state.pending.get(hand);
                if (edge == null || now > edge.expiresAt() + EPSILON) {
                    continue;
                }
                double startedAt = now - Math.max(0.0D, active.elapsed());
                double endsAt = startedAt + duration;
                ItemSwitchPlayback existing = state.playbacks.get(hand);
                if (existing == null || endsAt > existing.endsAt() + EPSILON) {
                    state.playbacks.put(hand, new ItemSwitchPlayback(
                            existing == null ? startedAt
                                    : Math.min(existing.startedAt(), startedAt),
                            endsAt, edge.generation()));
                }
                controllerResolvedHands.add(hand);
            }
        }
        // Every newly-entered HOLD controller in this sample contributes to the
        // maximum endpoint. Once a positive major clip was found, disarm the edge so
        // a later steady/idle state instance cannot reopen or extend the window.
        controllerResolvedHands.forEach(state.pending::remove);

        state.exitOwnershipUntil.entrySet().removeIf(entry ->
                now > entry.getValue() + EPSILON);
        state.playbacks.entrySet().removeIf(entry -> {
            ItemSwitchPlayback playback = entry.getValue();
            if (now <= playback.endsAt() + EPSILON) {
                return false;
            }
            double ownershipUntil = playback.endsAt()
                    + ITEM_SWITCH_EXIT_BLEND_SECONDS;
            if (now <= ownershipUntil + EPSILON) {
                state.exitOwnershipUntil.merge(
                        entry.getKey(), ownershipUntil, Math::max);
            }
            return true;
        });
        state.pending.entrySet().removeIf(entry ->
                now > entry.getValue().expiresAt() + EPSILON);

        LinkedHashSet<InteractionHand> activeHands = new LinkedHashSet<>();
        long activeGeneration = 1L;
        for (InteractionHand hand : InteractionHand.values()) {
            ItemSwitchPlayback playback = state.playbacks.get(hand);
            if (enabledHands.contains(hand) && playback != null) {
                activeHands.add(hand);
                activeGeneration = 31L * activeGeneration + playback.generation();
            }
        }
        // Keep still-valid observations while the resolved multiplayer display state
        // is unavailable/disabled. If an ON snapshot arrives before the authored
        // transition ends, evaluation catches up at the original HOLD clock.
        return activeHands.isEmpty() ? null : new ItemSwitchPose(
                main, movement, activeHands, enabledHands, activeGeneration);
    }

    private float controllerItemSwitchDuration(
            AnimationControllerProgram.ActiveAnimation active) {
        if (holdControllerHands(active.controllerName()).isEmpty()) {
            return 0.0F;
        }
        ClipProgram program = controllerClips.get(normalize(active.name()));
        return program == null ? 0.0F : program.itemSwitchDuration();
    }

    @Nullable
    private static InteractionHand holdHand(String clipName) {
        String normalized = normalize(clipName);
        if (normalized.startsWith("hold_offhand")) {
            return InteractionHand.OFF_HAND;
        }
        return normalized.startsWith("hold_mainhand")
                ? InteractionHand.MAIN_HAND : null;
    }

    /** Hands whose live use/rebound input is currently suppressing the hold controller. */
    Set<InteractionHand> customFullBodyInputHands(
            List<AutomaticAnimationSelector.ActiveClip> automatic) {
        LinkedHashSet<InteractionHand> result = new LinkedHashSet<>();
        for (AutomaticAnimationSelector.ActiveClip active : automatic) {
            if (!customHeldItems.replacesBodyPose(active.name())) {
                continue;
            }
            AnimationConditionMatcher.ItemAction action =
                    customHeldItems.clipAction(active.name());
            InteractionHand hand = customHeldItems.replacementHand(active.name());
            if (hand != null && (action == AnimationConditionMatcher.ItemAction.USE
                    || action == AnimationConditionMatcher.ItemAction.SWING)) {
                result.add(hand);
            }
        }
        return Set.copyOf(result);
    }

    /**
     * Keeps an authored bow release playing once after Epic Fight's short rebound signal ends.
     * The raw list remains the authority for pausing the hold controller; this retained list is
     * only the controller playback/whole-body ownership view.
     */
    List<AutomaticAnimationSelector.ActiveClip> updateFullBodySwingPlayback(
            List<AutomaticAnimationSelector.ActiveClip> rawAutomatic,
            double now, FullBodySwingState state) {
        AutomaticAnimationSelector.ActiveClip rawSwing = null;
        InteractionHand rawHand = null;
        ClipProgram rawProgram = null;
        for (AutomaticAnimationSelector.ActiveClip active : rawAutomatic) {
            if (!customHeldItems.replacesBodyPose(active.name())
                    || customHeldItems.clipAction(active.name())
                    != AnimationConditionMatcher.ItemAction.SWING) {
                continue;
            }
            ClipProgram program = automaticClips.get(active.name());
            InteractionHand hand = customHeldItems.replacementHand(active.name());
            if (program != null && hand != null) {
                rawSwing = active;
                rawHand = hand;
                rawProgram = program;
                break;
            }
        }

        FullBodySwingPlayback playback = state.playback;
        if (rawSwing == null) {
            state.rawSwingConsumed = false;
        } else if (rawSwing.restarted()) {
            state.rawSwingConsumed = false;
        }
        if (rawSwing != null && !state.rawSwingConsumed
                && (playback == null || rawSwing.restarted()
                || !playback.clipName().equals(normalize(rawSwing.name()))
                || playback.hand() != rawHand)) {
            double startedAt = now - Math.max(0.0D, rawSwing.elapsed());
            playback = new FullBodySwingPlayback(normalize(rawSwing.name()), rawHand,
                    startedAt, Math.max(0.0D, rawProgram.duration()));
            state.playback = playback;
            state.endpointPublished = false;
        }

        AutomaticAnimationSelector.ActiveClip retained = null;
        if (playback != null) {
            double elapsed = Math.max(0.0D, now - playback.startedAt());
            if (elapsed <= playback.duration() + EPSILON) {
                boolean restarted = rawSwing != null && rawSwing.restarted();
                retained = new AutomaticAnimationSelector.ActiveClip(
                        playback.clipName(), Math.min(elapsed, playback.duration()),
                        restarted);
                if (elapsed + EPSILON >= playback.duration()) {
                    state.endpointPublished = true;
                }
            } else if (!state.endpointPublished) {
                // A render sample may jump across the exact endpoint. Publish the
                // clamped final pose once so the ownership transition snapshots the
                // authored endpoint instead of an arbitrary earlier frame.
                retained = new AutomaticAnimationSelector.ActiveClip(
                        playback.clipName(), playback.duration(),
                        rawSwing != null && rawSwing.restarted());
                state.endpointPublished = true;
            } else {
                state.playback = null;
                state.endpointPublished = false;
                if (rawSwing != null) {
                    // A long Epic Fight rebound must not repeatedly restart an authored
                    // release that has already completed. A new raw restart token clears
                    // this guard above; raw disappearance clears it for the next action.
                    state.rawSwingConsumed = true;
                }
            }
        }

        if (rawSwing == null && retained == null) {
            return rawAutomatic;
        }
        List<AutomaticAnimationSelector.ActiveClip> result =
                new ArrayList<>(rawAutomatic.size() + (rawSwing == null ? 1 : 0));
        for (AutomaticAnimationSelector.ActiveClip active : rawAutomatic) {
            if (active == rawSwing) {
                if (retained != null) {
                    result.add(retained);
                }
            } else {
                result.add(active);
            }
        }
        if (rawSwing == null && retained != null) {
            result.add(retained);
        }
        return List.copyOf(result);
    }

    @Nullable
    private FullBodyEnding updateFullBodyEnding(
            RuntimeState state,
            List<AutomaticAnimationSelector.ActiveClip> automatic,
            double now) {
        FullBodyObservation current = null;
        for (AutomaticAnimationSelector.ActiveClip active : automatic) {
            ClipProgram program = automaticClips.get(active.name());
            if (program == null || !customHeldItems.replacesBodyPose(active.name())
                    || automaticTime(program, active.elapsed()) < 0.0F) {
                continue;
            }
            InteractionHand hand = customHeldItems.replacementHand(active.name());
            AnimationConditionMatcher.ItemAction action =
                    customHeldItems.clipAction(active.name());
            if (hand != null && action != null) {
                current = new FullBodyObservation(active, hand, action);
                break;
            }
        }

        FullBodyObservation previous = state.fullBodyObservation;
        if (current != null
                && current.action() == AnimationConditionMatcher.ItemAction.USE) {
            state.fullBodyEnding = null;
        } else if (previous != null && shouldStartFullBodyEnding(
                previous.action(), previous.hand(),
                current == null ? null : current.action(),
                current == null ? null : current.hand())) {
            // Item release can clear isUsingItem one render frame before Epic Fight
            // exposes the matching swing animation. Start the ending transition at
            // the disappearance of use instead of requiring both signals at once.
            PoseLayerSnapshot snapshot = state.fullBodyActionSnapshotClip.equals(
                    normalize(previous.active().name()))
                    ? state.fullBodyActionSnapshot.copy() : null;
            FullBodyCompositeSnapshot compositeSnapshot =
                    state.fullBodyCompositeSnapshot.copyIfValid();
            state.fullBodyEnding = new FullBodyEnding(previous.active(),
                    previous.hand(), now, 1.0F, snapshot, compositeSnapshot);
        }
        state.fullBodyObservation = current;

        FullBodyEnding ending = state.fullBodyEnding;
        if (ending == null) {
            return null;
        }
        float weight = fullBodyEndingWeight(now - ending.startedAt());
        if (weight <= 0.0F) {
            state.fullBodyEnding = null;
            return null;
        }
        FullBodyEnding updated = new FullBodyEnding(ending.active(), ending.hand(),
                ending.startedAt(), weight, ending.snapshot(),
                ending.compositeSnapshot());
        state.fullBodyEnding = updated;
        return updated;
    }

    static boolean shouldStartFullBodyEnding(
            AnimationConditionMatcher.ItemAction previousAction,
            InteractionHand previousHand,
            @Nullable AnimationConditionMatcher.ItemAction currentAction,
            @Nullable InteractionHand currentHand) {
        if (previousAction == AnimationConditionMatcher.ItemAction.USE) {
            return currentAction == null
                    || currentAction == AnimationConditionMatcher.ItemAction.SWING
                    && previousHand == currentHand;
        }
        return previousAction == AnimationConditionMatcher.ItemAction.SWING
                && currentAction == null;
    }

    static float fullBodyEndingWeight(double elapsedSeconds) {
        return (float) Math.max(0.0D, Math.min(1.0D,
                1.0D - elapsedSeconds / FULL_BODY_END_TRANSITION_SECONDS));
    }

    /**
     * Keeps the model-authored draw/release pose aimed while it is evaluated live. Once
     * the final YSM skin has been frozen, its blend target must use ordinary head yaw;
     * changing that target only after the three-tick blend would create a final-frame snap.
     */
    static boolean shouldUseCustomBowHeadYaw(boolean liveFullBodyPose,
                                             boolean endingActive,
                                             boolean endingUsesCompositeSnapshot) {
        return liveFullBodyPose || endingActive && !endingUsesCompositeSnapshot;
    }

    static boolean compatOwnsRouletteSound(boolean playerEntity) {
        return !playerEntity;
    }

    private boolean isPausedHoldClip(String clipName,
                                     Set<InteractionHand> fullBodyHands) {
        for (InteractionHand hand : fullBodyHands) {
            if (customHeldItems.isHoldClipForHand(clipName, hand)) {
                return true;
            }
        }
        return false;
    }

    /** Numeric state history; a departing provider is never executed to obtain the fade source. */
    private static final class BuiltinPoseTransition {
        private final int policy;
        private final Map<PoseScratch, BuiltinPoseLayer> layers = new LinkedHashMap<>();
        private final ControllerScaleTransition visibility;
        private boolean baseHeadPitch, baseHeadYaw;

        private BuiltinPoseTransition(EvaluationScratch scratch, int policy) {
            this.policy = policy;
            visibility = new ControllerScaleTransition(scratch.visibilityScales.length);
            layers.put(scratch.parallelPose, new BuiltinPoseLayer(scratch.parallelPose));
            layers.put(scratch.wholeModelPose, new BuiltinPoseLayer(scratch.wholeModelPose));
            layers.put(scratch.heldItemPose, new BuiltinPoseLayer(scratch.heldItemPose));
            if (scratch.authoredPose != null) {
                layers.put(scratch.authoredPose, new BuiltinPoseLayer(scratch.authoredPose));
            }
        }

        private ScriptLayerTransition layer(PoseScratch pose) { return layers.get(pose).transition; }

        private void begin(AnimationControllerProgram.BuiltinSlot slot, boolean shortestPath, EvaluationScratch scratch) {
            baseHeadPitch = scratch.authoredHeadPitch;
            baseHeadYaw = scratch.authoredHeadYaw;
            MolangScriptRuntime.Transition timing = new MolangScriptRuntime.Transition(
                    slot.generation(), slot.progress(), false);
            // Hardcoded provider scales switch immediately, as in official YSM.
            // Ordinary Bedrock states retain their authored scale transition.
            float scaleProgress = slot.builtin() ? 1.0F : slot.progress();
            layers.values().forEach(layer -> layer.begin(timing, shortestPath, scaleProgress));
            visibility.begin(slot.generation(), scaleProgress,
                    scratch.visibilityScales, scratch.hasVisibilityScale);
        }

        private void apply(EvaluationScratch scratch) {
            scratch.authoredHeadPitch = baseHeadPitch;
            scratch.authoredHeadYaw = baseHeadYaw;
            for (BuiltinPoseLayer layer : layers.values()) {
                layer.restoreBase();
                boolean applied = layer.transition.apply(scratch, layer.capture, 1.0F);
                applied |= layer.scale.apply(layer.transition.target.scales, layer.transition.target.hasScale);
                if (layer.capture != null) {
                    for (int index = 0; index < layer.transition.target.scales.length; index++) {
                        if (layer.scale.contributes(index)) {
                            layer.capture.captureScale(index, layer.transition.target.scales[index]);
                        }
                    }
                }
                // Preserve the current body policy, including the first zero-progress frame.
                if (layer.transition.target == scratch.wholeModelPose
                        && (policy & (1 | 2 | 4 | 64 | 128)) != 0) {
                    scratch.replaceEpicFightPose |= applied;
                }
            }
            visibility.apply(scratch.visibilityScales, scratch.hasVisibilityScale);
            for (BuiltinPoseLayer layer : layers.values()) {
                if (layer.capture == null) continue;
                for (int index = 0; index < scratch.visibilityScales.length; index++) {
                    if (visibility.contributes(index)) {
                        layer.capture.captureVisibilityScale(index, scratch.visibilityScales[index]);
                    }
                }
            }
        }
    }

    private static final class BuiltinPoseLayer {
        private final ScriptLayerTransition transition;
        private final ControllerScaleTransition scale;
        private PoseLayerSnapshot capture;
        private final float[][] positions, rotations;
        private final boolean[] hasPosition, hasRotation;

        private BuiltinPoseLayer(PoseScratch target) {
            transition = new ScriptLayerTransition(target, ApplyMode.OVERRIDE, PoseTransform.NONE);
            scale = new ControllerScaleTransition(target.scales.length);
            positions = new float[target.positions.length][3];
            rotations = new float[target.rotations.length][3];
            hasPosition = new boolean[positions.length];
            hasRotation = new boolean[rotations.length];
        }

        private void begin(MolangScriptRuntime.Transition timing, boolean shortestPath, float scaleProgress) {
            PoseScratch target = transition.target;
            capture = null;
            scale.begin(timing.generation(), scaleProgress, target.scales, target.hasScale);
            for (int index = 0; index < positions.length; index++) {
                System.arraycopy(target.positions[index], 0, positions[index], 0, 3);
                System.arraycopy(target.rotations[index], 0, rotations[index], 0, 3);
            }
            System.arraycopy(target.hasPosition, 0, hasPosition, 0, hasPosition.length);
            System.arraycopy(target.hasRotation, 0, hasRotation, 0, hasRotation.length);
            transition.begin(timing, shortestPath);
        }

        private void restoreBase() {
            PoseScratch target = transition.target;
            for (int index = 0; index < positions.length; index++) {
                System.arraycopy(positions[index], 0, target.positions[index], 0, 3);
                System.arraycopy(rotations[index], 0, target.rotations[index], 0, 3);
            }
            System.arraycopy(hasPosition, 0, target.hasPosition, 0, hasPosition.length);
            System.arraycopy(hasRotation, 0, target.hasRotation, 0, hasRotation.length);
        }
    }

    /** Pose-only history for one script slot; never retains an executable old clip. */
    private static final class ScriptLayerTransition {
        private final PoseScratch target;
        private final ApplyMode mode;
        private final PoseTransform transform;
        private final ScriptPoseTransition pose;
        private long generation = Long.MIN_VALUE;
        private float progress;
        private boolean paused;
        private boolean sourceHeadPitch, sourceHeadYaw;
        private boolean lastHeadPitch, lastHeadYaw;
        private boolean currentHeadPitch, currentHeadYaw;

        private ScriptLayerTransition(PoseScratch target, ApplyMode mode, PoseTransform transform) {
            this.target = target;
            this.mode = mode;
            this.transform = transform;
            pose = new ScriptPoseTransition(target.positions.length);
        }

        private void begin(MolangScriptRuntime.Transition transition) {
            begin(transition, false);
        }

        private void begin(MolangScriptRuntime.Transition transition, boolean shortestPath) {
            if (generation != transition.generation()) {
                sourceHeadPitch = !transition.discardPrevious() && lastHeadPitch;
                sourceHeadYaw = !transition.discardPrevious() && lastHeadYaw;
                generation = transition.generation();
            }
            currentHeadPitch = false;
            currentHeadYaw = false;
            progress = transition.progress();
            paused = transition.paused();
            pose.begin(generation, progress, transition.discardPrevious(), shortestPath);
        }

        private boolean apply(EvaluationScratch scratch, @Nullable PoseLayerSnapshot capture,
                              float outputWeight) {
            boolean applied = pose.apply(target.rotations, target.hasRotation,
                    target.positions, target.hasPosition, outputWeight);
            lastHeadPitch = currentHeadPitch || progress < 1.0F && sourceHeadPitch;
            lastHeadYaw = currentHeadYaw || progress < 1.0F && sourceHeadYaw;
            if (target == scratch.wholeModelPose) {
                scratch.authoredHeadPitch |= lastHeadPitch;
                scratch.authoredHeadYaw |= lastHeadYaw;
            }
            if (capture != null) {
                for (int index = 0; index < target.positions.length; index++) {
                    if (pose.hasPosition(index)) capture.capturePosition(index, target.positions[index]);
                    if (pose.hasRotation(index)) capture.captureRotation(index, target.rotations[index]);
                }
            }
            if (scratch.activeBuiltinTransition != null) {
                ScriptLayerTransition outer = scratch.activeBuiltinTransition.layer(target);
                pose.appendDisplayedTo(outer.pose);
                outer.currentHeadPitch |= lastHeadPitch;
                outer.currentHeadYaw |= lastHeadYaw;
            }
            return applied;
        }
    }

    @Nullable
    private ScriptLayerTransition scriptTransition(String timelineKey, PoseScratch target,
            ApplyMode mode, PoseTransform transform, EvaluationScratch scratch) {
        String channel = null;
        boolean mirroredLadderArm = timelineKey.endsWith(":natural_right_arm");
        if (mirroredLadderArm) {
            MolangScriptRuntime.Output main = scratch.scriptOutputs.get("player.main");
            String clip = timelineKey.substring(0, timelineKey.length() - ":natural_right_arm".length());
            if (main != null && main.name().equals(clip)) channel = "player.main";
        } else if (timelineKey.startsWith("script/")) {
            int end = timelineKey.lastIndexOf('/');
            if (end > "script/".length()) channel = timelineKey.substring("script/".length(), end);
        } else {
            // A bypass retains the ordinary provider and its original timeline key.
            // Only its numeric pose output participates in the slot's transition.
            for (Map.Entry<String, MolangScriptRuntime.Output> entry : scratch.scriptOutputs.entrySet()) {
                if (!entry.getValue().overridden() && entry.getValue().name().equals(timelineKey)) {
                    channel = entry.getKey();
                    break;
                }
            }
        }
        MolangScriptRuntime.Output output = channel == null ? null : scratch.scriptOutputs.get(channel);
        if (output == null || output.transition() == null) return null;
        // The mirrored fallback is sampled separately from the original left arm.
        // Share timing, never its numeric pose history or mirroring policy.
        String stateKey = mirroredLadderArm ? channel + ":natural_right_arm" : channel;
        if (target == scratch.authoredPose) {
            // Native branches retain their own numeric history when humanoid pose
            // ownership changes. They share the controller clock, never a pose cache.
            stateKey = "authored:" + stateKey;
        }
        ScriptLayerTransition state = scratch.scriptTransitions.get(stateKey);
        // An Epic Fight action or a changed attachment target must never inherit
        // full-body tracks captured under a different ownership/mirroring policy.
        if (state == null || state.target != target || state.mode != mode || state.transform != transform) {
            state = new ScriptLayerTransition(target, mode, transform);
            scratch.scriptTransitions.put(stateKey, state);
        }
        scratch.sampledScriptTransitions.add(stateKey);
        state.begin(output.transition());
        return state;
    }

    private boolean applyEmptyScriptTransition(String timelineKey, PoseScratch target,
                                               ApplyMode mode, EvaluationScratch scratch) {
        ScriptLayerTransition transition = scriptTransition(
                timelineKey, target, mode, PoseTransform.NONE, scratch);
        if (scratch.authoredPose != null && target != scratch.authoredPose) {
            ScriptLayerTransition authored = scriptTransition(timelineKey,
                    scratch.authoredPose, authoredMode(mode), PoseTransform.NONE, scratch);
            if (authored != null) {
                authored.apply(scratch, null, 1.0F);
            }
        }
        return transition != null && transition.apply(scratch, null, 1.0F);
    }

    private boolean evaluateProgram(ClipProgram program, float localTime,
                                    ExpressionEngine.Environment environment,
                                    RuntimeState runtimeState, PoseScratch pose,
                                    ApplyMode applyMode, EvaluationScratch scratch) {
        return evaluateProgram(program, localTime, environment, runtimeState, pose,
                applyMode, 1.0F, false, program.clip().name(), true, scratch, null);
    }

    private boolean evaluateProgram(ClipProgram program, float localTime,
                                    ExpressionEngine.Environment environment,
                                    RuntimeState runtimeState, PoseScratch pose,
                                    ApplyMode applyMode, EvaluationScratch scratch,
                                    @Nullable PoseLayerSnapshot capture) {
        return evaluateProgram(program, localTime, environment, runtimeState, pose,
                applyMode, 1.0F, false, program.clip().name(), true, scratch, capture,
                PoseTransform.NONE);
    }

    private boolean evaluateProgram(ClipProgram program, float localTime,
                                    ExpressionEngine.Environment environment,
                                    RuntimeState runtimeState, PoseScratch pose,
                                    ApplyMode applyMode, EvaluationScratch scratch,
                                    @Nullable PoseLayerSnapshot capture,
                                    PoseTransform transform) {
        return evaluateProgram(program, localTime, environment, runtimeState, pose,
                applyMode, 1.0F, false, program.clip().name(), true, scratch, capture,
                transform);
    }

    private boolean evaluateProgram(ClipProgram program, float localTime,
                                    ExpressionEngine.Environment environment,
                                    RuntimeState runtimeState, PoseScratch pose,
                                    ApplyMode applyMode, float externalWeight,
                                    boolean shortestPath, String timelineKey,
                                    boolean soundOutputEnabled, EvaluationScratch scratch) {
        return evaluateProgram(program, localTime, environment, runtimeState, pose,
                applyMode, externalWeight, shortestPath, timelineKey,
                soundOutputEnabled, scratch, null, PoseTransform.NONE);
    }

    private boolean evaluateProgram(ClipProgram program, float localTime,
                                    ExpressionEngine.Environment environment,
                                    RuntimeState runtimeState, PoseScratch pose,
                                    ApplyMode applyMode, float externalWeight,
                                    boolean shortestPath, String timelineKey,
                                    boolean soundOutputEnabled, EvaluationScratch scratch,
                                    @Nullable PoseLayerSnapshot capture) {
        return evaluateProgram(program, localTime, environment, runtimeState, pose,
                applyMode, externalWeight, shortestPath, timelineKey,
                soundOutputEnabled, scratch, capture, PoseTransform.NONE);
    }

    private boolean evaluateProgram(ClipProgram program, float localTime,
                                    ExpressionEngine.Environment environment,
                                    RuntimeState runtimeState, PoseScratch pose,
                                    ApplyMode applyMode, float externalWeight,
                                    boolean shortestPath, String timelineKey,
                                    boolean soundOutputEnabled, EvaluationScratch scratch,
                                    @Nullable PoseLayerSnapshot capture,
                                    PoseTransform transform) {
        return evaluateProgram(program, localTime, environment, runtimeState, pose,
                applyMode, externalWeight, shortestPath, timelineKey,
                soundOutputEnabled, scratch, capture, transform,
                BoneSelection.ALL);
    }

    private boolean evaluateProgram(ClipProgram program, float localTime,
                                    ExpressionEngine.Environment environment,
                                    RuntimeState runtimeState, PoseScratch pose,
                                    ApplyMode applyMode, float externalWeight,
                                    boolean shortestPath, String timelineKey,
                                    boolean soundOutputEnabled, EvaluationScratch scratch,
                                    @Nullable PoseLayerSnapshot capture,
                                    PoseTransform transform,
                                    BoneSelection selection) {
        if (selection == BoneSelection.AUTHORED_ONLY) {
            environment = poseOnlyEnvironment(environment);
        }
        ScriptLayerTransition transition = selection == BoneSelection.AUTHORED_ONLY ? null
                : scriptTransition(timelineKey, pose, applyMode, transform, scratch);
        PoseScratch authoredPose = selection != BoneSelection.LEFT_ARM_CONTROLS
                ? scratch.authoredPose : null;
        ApplyMode authoredMode = authoredMode(applyMode);
        ScriptLayerTransition authoredTransition = authoredPose == null ? null
                : scriptTransition(timelineKey, authoredPose, authoredMode,
                PoseTransform.NONE, scratch);
        if (transition != null && transition.paused
                || authoredTransition != null && authoredTransition.paused) return false;
        ScriptLayerTransition outer = scratch.activeBuiltinTransition == null ? null
                : scratch.activeBuiltinTransition.layer(pose);
        ScriptLayerTransition authoredOuter = authoredPose == null
                || scratch.activeBuiltinTransition == null ? null
                : scratch.activeBuiltinTransition.layer(authoredPose);
        if (capture != null && scratch.activeBuiltinTransition != null) {
            scratch.activeBuiltinTransition.layers.get(pose).capture = capture;
        }
        EntityAnimationEnvironment entityEnvironment = entityEnvironment(environment);
        if (entityEnvironment != null) {
            entityEnvironment.clipTime(localTime);
            entityEnvironment.soundScope(timelineKey);
        }
        SnapshotExpressionEnvironment snapshot = snapshotEnvironment(environment);
        if (snapshot != null) {
            snapshot.clipTime(localTime);
        }
        if (runtimeState != null) {
            boolean previousSoundOutput = entityEnvironment == null
                    || entityEnvironment.soundOutputEnabled();
            if (entityEnvironment != null) {
                entityEnvironment.soundOutputEnabled(soundOutputEnabled);
            }
            try {
                fireTimeline(program.clip(), timelineKey, localTime, environment,
                        runtimeState.lastLocalTime);
            } finally {
                if (entityEnvironment != null) {
                    entityEnvironment.soundOutputEnabled(previousSoundOutput);
                }
            }
        }
        float clipWeight = finite(evaluate(program.clip().blendWeight(), environment), 1.0F);
        float blendWeight = finite(clipWeight * finite(externalWeight, 0.0F), 0.0F);
        if (Math.abs(blendWeight) <= EPSILON) {
            if (authoredTransition != null) {
                authoredTransition.apply(scratch, null, externalWeight);
            }
            return transition != null && transition.apply(scratch, capture, externalWeight);
        }
        boolean appliedPose = false;
        for (BoneProgram bone : program.bones()) {
            if (!selection.accepts(bone)) {
                continue;
            }
            int visibilityIndex = selection == BoneSelection.AUTHORED_ONLY ? -1
                    : transform == PoseTransform.MIRROR_X
                    ? bone.mirroredVisibilityIndex() : bone.visibilityIndex();
            int auxiliaryIndex = selection == BoneSelection.AUTHORED_ONLY ? -1
                    : bone.epicFightOwned()
                    && applyMode != ApplyMode.FULL_BODY
                    ? -1 : transform == PoseTransform.MIRROR_X
                    ? bone.mirroredAuxiliaryIndex() : bone.auxiliaryIndex();
            int authoredIndex = authoredPose != null && bone.authoredInfluence()
                    ? bone.auxiliaryIndex() : -1;
            if (bone.rotation() != null) {
                sample(bone.rotation(), localTime, environment, scratch.sample, scratch);
                if (authoredIndex >= 0) {
                    recordAuthoredVector(authoredPose, authoredIndex, true,
                            scratch.sample, authoredMode, shortestPath, clipWeight,
                            blendWeight, authoredTransition, authoredOuter);
                }
                if (auxiliaryIndex >= 0) {
                    appliedPose = true;
                    int auxiliary = auxiliaryIndex;
                    if (pose == scratch.wholeModelPose
                            && headControlAuxiliaryIndices.contains(auxiliary)) {
                        scratch.authoredHeadPitch |= program.authoredHeadPitch();
                        scratch.authoredHeadYaw |= program.authoredHeadYaw();
                        if (transition != null) {
                            transition.currentHeadPitch |= program.authoredHeadPitch();
                            transition.currentHeadYaw |= program.authoredHeadYaw();
                        }
                        if (outer != null) {
                            outer.currentHeadPitch |= program.authoredHeadPitch();
                            outer.currentHeadYaw |= program.authoredHeadYaw();
                        }
                    }
                    float[] target = new float[]{
                            radians(-finite(scratch.sample[0], 0.0F)),
                            radians(-finite(scratch.sample[1], 0.0F)),
                            radians(finite(scratch.sample[2], 0.0F))};
                    if (transform == PoseTransform.MIRROR_X) {
                        // M * Rz(z) * Ry(y) * Rx(x) * M, M=diag(-1,1,1),
                        // is Rz(-z) * Ry(-y) * Rx(x). This exact reflection avoids
                        // handedness-dependent elbow twists from naïvely negating X.
                        target[1] = -target[1];
                        target[2] = -target[2];
                    }
                    if (transition != null) {
                        transition.pose.rotation(auxiliary, target, clipWeight,
                                applyMode == ApplyMode.PARALLEL);
                    } else {
                        if (outer != null) outer.pose.rotation(auxiliary, target, blendWeight,
                                applyMode == ApplyMode.PARALLEL);
                        for (int axis = 0; axis < 3; axis++) {
                            if (applyMode == ApplyMode.PARALLEL) {
                                pose.rotations[auxiliary][axis] += target[axis] * blendWeight;
                            } else {
                                float previous = pose.hasRotation[auxiliary]
                                        ? pose.rotations[auxiliary][axis] : 0.0F;
                                float difference = target[axis] - previous;
                                if (shortestPath) {
                                    difference = shortestRadians(difference);
                                }
                                pose.rotations[auxiliary][axis] = previous
                                        + difference * blendWeight;
                            }
                        }
                    }
                    if (transition == null) pose.hasRotation[auxiliary] = true;
                    if (capture != null && transition == null) {
                        capture.captureRotation(auxiliary, pose.rotations[auxiliary]);
                    }
                }
            }
            if (bone.position() != null) {
                sample(bone.position(), localTime, environment, scratch.sample, scratch);
                if (authoredIndex >= 0) {
                    recordAuthoredVector(authoredPose, authoredIndex, false,
                            scratch.sample, authoredMode, shortestPath, clipWeight,
                            blendWeight, authoredTransition, authoredOuter);
                }
                if (auxiliaryIndex >= 0) {
                    appliedPose = true;
                    int auxiliary = auxiliaryIndex;
                    float[] target = new float[]{
                            -finite(scratch.sample[0], 0.0F) / 16.0F,
                            finite(scratch.sample[1], 0.0F) / 16.0F,
                            finite(scratch.sample[2], 0.0F) / 16.0F};
                    if (transform == PoseTransform.MIRROR_X) {
                        target[0] = -target[0];
                    }
                    if (transition != null) {
                        transition.pose.position(auxiliary, target, clipWeight,
                                applyMode == ApplyMode.PARALLEL);
                    } else {
                        if (outer != null) outer.pose.position(auxiliary, target, blendWeight,
                                applyMode == ApplyMode.PARALLEL);
                        for (int axis = 0; axis < 3; axis++) {
                            float previous = applyMode != ApplyMode.PARALLEL
                                    && pose.hasPosition[auxiliary]
                                    ? pose.positions[auxiliary][axis] : 0.0F;
                            pose.positions[auxiliary][axis] = previous
                                    + (target[axis] - previous) * blendWeight;
                        }
                    }
                    if (transition == null) pose.hasPosition[auxiliary] = true;
                    if (capture != null && transition == null) {
                        capture.capturePosition(auxiliary, pose.positions[auxiliary]);
                    }
                }
            }
            if (bone.scale() != null) {
                sample(bone.scale(), localTime, environment, scratch.sample, scratch);
                if (authoredIndex >= 0) {
                    recordAuthoredScale(authoredPose, authoredIndex, scratch.sample,
                            authoredMode, blendWeight, scratch);
                }
                if (visibilityIndex >= 0) {
                    for (int axis = 0; axis < 3; axis++) {
                        float previous = applyMode != ApplyMode.PARALLEL
                                && scratch.hasVisibilityScale[visibilityIndex]
                                ? scratch.visibilityScales[visibilityIndex][axis] : 1.0F;
                        float target = finite(scratch.sample[axis], 1.0F);
                        float value = finite(previous
                                + (target - previous) * blendWeight, 1.0F);
                        scratch.visibilityScales[visibilityIndex][axis] = value;
                        if (auxiliaryIndex >= 0) {
                            appliedPose = true;
                            pose.scales[auxiliaryIndex][axis] = value;
                        }
                    }
                    scratch.hasVisibilityScale[visibilityIndex] = true;
                    if (scratch.activeBuiltinTransition != null) {
                        scratch.activeBuiltinTransition.visibility.record(visibilityIndex,
                                scratch.visibilityScales[visibilityIndex]);
                        if (auxiliaryIndex >= 0) {
                            scratch.activeBuiltinTransition.layers.get(pose).scale.record(auxiliaryIndex,
                                    pose.scales[auxiliaryIndex]);
                        }
                    }
                    if (capture != null) {
                        capture.captureVisibilityScale(visibilityIndex,
                                scratch.visibilityScales[visibilityIndex]);
                    }
                    if (auxiliaryIndex >= 0) {
                        pose.hasScale[auxiliaryIndex] = true;
                        if (capture != null) {
                            capture.captureScale(auxiliaryIndex,
                                    pose.scales[auxiliaryIndex]);
                        }
                    }
                }
            }
        }
        if (authoredTransition != null) {
            authoredTransition.apply(scratch, null, externalWeight);
        }
        if (transition != null) appliedPose |= transition.apply(scratch, capture, externalWeight);
        return appliedPose;
    }

    private static ApplyMode authoredMode(ApplyMode mode) {
        return mode == ApplyMode.PARALLEL ? ApplyMode.PARALLEL : ApplyMode.OVERRIDE;
    }

    /**
     * Copies an already-sampled channel into the connected native hierarchy. In
     * particular, shared root expressions and their side effects execute only once.
     * The second destination is numeric state, not a second animation evaluation.
     */
    private static void recordAuthoredVector(
            PoseScratch pose, int auxiliary, boolean rotation, double[] sampled,
            ApplyMode mode, boolean shortestPath, float clipWeight, float blendWeight,
            @Nullable ScriptLayerTransition transition,
            @Nullable ScriptLayerTransition outer) {
        float[] value = rotation ? new float[]{
                radians(-finite(sampled[0], 0.0F)),
                radians(-finite(sampled[1], 0.0F)),
                radians(finite(sampled[2], 0.0F))}
                : new float[]{-finite(sampled[0], 0.0F) / 16.0F,
                finite(sampled[1], 0.0F) / 16.0F,
                finite(sampled[2], 0.0F) / 16.0F};
        if (transition != null) {
            if (rotation) transition.pose.rotation(auxiliary, value, clipWeight,
                    mode == ApplyMode.PARALLEL);
            else transition.pose.position(auxiliary, value, clipWeight,
                    mode == ApplyMode.PARALLEL);
            return;
        }
        if (outer != null) {
            if (rotation) outer.pose.rotation(auxiliary, value, blendWeight,
                    mode == ApplyMode.PARALLEL);
            else outer.pose.position(auxiliary, value, blendWeight,
                    mode == ApplyMode.PARALLEL);
        }
        float[] destination = rotation ? pose.rotations[auxiliary]
                : pose.positions[auxiliary];
        boolean[] written = rotation ? pose.hasRotation : pose.hasPosition;
        for (int axis = 0; axis < 3; axis++) {
            if (rotation && mode == ApplyMode.PARALLEL) {
                destination[axis] += value[axis] * blendWeight;
            } else {
                float previous = mode != ApplyMode.PARALLEL && written[auxiliary]
                        ? destination[axis] : 0.0F;
                float difference = value[axis] - previous;
                if (rotation && shortestPath) difference = shortestRadians(difference);
                destination[axis] = previous + difference * blendWeight;
            }
        }
        written[auxiliary] = true;
    }

    private static void recordAuthoredScale(
            PoseScratch pose, int auxiliary, double[] sampled,
            ApplyMode mode, float weight, EvaluationScratch scratch) {
        for (int axis = 0; axis < 3; axis++) {
            float previous = mode != ApplyMode.PARALLEL && pose.hasScale[auxiliary]
                    ? pose.scales[auxiliary][axis] : 1.0F;
            float target = finite(sampled[axis], 1.0F);
            pose.scales[auxiliary][axis] = finite(
                    previous + (target - previous) * weight, 1.0F);
        }
        pose.hasScale[auxiliary] = true;
        if (scratch.activeBuiltinTransition != null) {
            scratch.activeBuiltinTransition.layers.get(pose).scale.record(
                    auxiliary, pose.scales[auxiliary]);
        }
    }

    private static boolean trackUsesQuery(
            AnimationClip.Track track, int axis, Set<Integer> queries) {
        if (track == null || axis < 0 || axis > 2 || queries.isEmpty()) {
            return false;
        }
        for (AnimationClip.Keyframe keyframe : track.keyframes()) {
            if (valueUsesQuery(keyframe.value(), axis, queries)
                    || valueUsesQuery(keyframe.incomingValue(), axis, queries)) {
                return true;
            }
        }
        return false;
    }

    private static boolean valueUsesQuery(
            @Nullable AnimationClip.VectorValue value,
            int axis, Set<Integer> queries) {
        ExpressionEngine.Expression expression = value == null
                ? null : value.compiledExpression(axis);
        return expression != null && expression.dependencies().querySlots().stream()
                .anyMatch(queries::contains);
    }

    static double stableSampleTime(int tickCount, double sampledNow,
                                   int previousTickCount, double previousNow) {
        return previousNow >= 0.0D && tickCount >= previousTickCount
                && sampledNow < previousNow ? previousNow : sampledNow;
    }

    static boolean rouletteTimelineChanged(
            String previousAnimation, long previousGeneration,
            OfficialRoamingVariables.RouletteState state) {
        String nextAnimation = state.playing() ? state.animationName() : "";
        return !nextAnimation.isBlank()
                && (!nextAnimation.equals(previousAnimation)
                || state.generation() != previousGeneration);
    }

    private void resetScratch(EvaluationScratch scratch) {
        scratch.parallelPose.reset();
        scratch.wholeModelPose.reset();
        scratch.heldItemPose.reset();
        if (scratch.authoredPose != null) {
            scratch.authoredPose.reset();
        }
        scratch.frameMovement = null;
        scratch.frameItemSwitch = null;
        scratch.frameMounted = null;
        scratch.frameRoulette = null;
        scratch.frameCustomFullBody = false;
        scratch.frameAuthoredTarget = null;
        scratch.replaceEpicFightPose = false;
        scratch.fullBodyBlendSource = null;
        scratch.fullBodyBlendWeight = 0.0F;
        scratch.movementPoseKey = null;
        scratch.mirrorOrdinaryMainhandBowSwitch = false;
        scratch.authoredHeadPitch = false;
        scratch.authoredHeadYaw = false;
        scratch.naturalLadderPose = false;
        scratch.suppressHeldItemPose = false;
        scratch.itemSwitchHands.clear();
        scratch.ladderItemsInHand.clear();
        Arrays.fill(scratch.replaceEpicFightAnchors, false);
        Arrays.fill(scratch.suppressParallelDeltas, false);
        Arrays.fill(scratch.heldItemAnchorJoints, -1);
        Arrays.fill(scratch.heldItemRelativePaths, null);
        Arrays.fill(scratch.heldItemBindRebases, null);
        Arrays.fill(scratch.hasVisibilityScale, false);
        for (float[] scale : scratch.visibilityScales) {
            Arrays.fill(scale, 1.0F);
        }
    }

    private void composeVisibility(EvaluationScratch scratch,
                                   Set<String> forcedHiddenRoots) {
        scratch.hiddenBones.clear();
        for (int index = 0; index < visibilityBones.size(); index++) {
            VisibilityBone bone = visibilityBones.get(index);
            boolean forcedHidden = forcedHiddenRoots.contains(
                    normalize(bone.bone().name()))
                    || bone.parentIndex() >= 0
                    && scratch.forcedHiddenSubtrees[bone.parentIndex()];
            scratch.forcedHiddenSubtrees[index] = forcedHidden;
            float own = scratch.hasVisibilityScale[index]
                    ? Math.min(scratch.visibilityScales[index][0],
                    Math.min(scratch.visibilityScales[index][1],
                            scratch.visibilityScales[index][2]))
                    : 1.0F;
            float inherited = bone.parentIndex() < 0 ? 1.0F
                    : scratch.effectiveScale[bone.parentIndex()];
            scratch.effectiveScale[index] = own * inherited;
            float displayedScale = scratch.effectiveScale[index];
            if (scratch.authoredPose != null) {
                int auxiliary = bone.auxiliaryIndex();
                float[] scale = auxiliary >= 0
                        && scratch.authoredPose.hasScale[auxiliary]
                        ? scratch.authoredPose.scales[auxiliary] : null;
                float authoredOwn = scale == null ? 1.0F
                        : Math.min(Math.abs(scale[0]),
                        Math.min(Math.abs(scale[1]), Math.abs(scale[2])));
                float authoredInherited = bone.parentIndex() < 0 ? 1.0F
                        : scratch.authoredEffectiveScale[bone.parentIndex()];
                scratch.authoredEffectiveScale[index] = authoredOwn * authoredInherited;
                if (bone.authoredPose() && !scratch.replaceEpicFightPose) {
                    displayedScale = scratch.authoredEffectiveScale[index];
                }
            }
            if (forcedHidden || displayedScale < HIDDEN_SCALE) {
                scratch.hiddenBones.add(bone.bone().name());
            }
        }
    }

    private void composeAuxiliaryMatrices(PoseScratch pose, EvaluationScratch scratch) {
        for (AuxiliaryBoneLayout.Entry entry : layout.entries()) {
            int auxiliary = entry.auxiliaryIndex();
            GeometryDocument.Bone bone = entry.bone();
            float px = bone.pivotX() + (pose.hasPosition[auxiliary]
                    ? pose.positions[auxiliary][0] : 0.0F);
            float py = bone.pivotY() + (pose.hasPosition[auxiliary]
                    ? pose.positions[auxiliary][1] : 0.0F);
            float pz = bone.pivotZ() + (pose.hasPosition[auxiliary]
                    ? pose.positions[auxiliary][2] : 0.0F);
            float rx = bone.rotationX()
                    + (pose.hasRotation[auxiliary] ? pose.rotations[auxiliary][0] : 0.0F);
            float ry = bone.rotationY()
                    + (pose.hasRotation[auxiliary] ? pose.rotations[auxiliary][1] : 0.0F);
            float rz = bone.rotationZ()
                    + (pose.hasRotation[auxiliary] ? pose.rotations[auxiliary][2] : 0.0F);
            float sx = pose.hasScale[auxiliary] ? pose.scales[auxiliary][0] : 1.0F;
            float sy = pose.hasScale[auxiliary] ? pose.scales[auxiliary][1] : 1.0F;
            float sz = pose.hasScale[auxiliary] ? pose.scales[auxiliary][2] : 1.0F;

            pose.localAnimated[auxiliary].translation(px, py, pz)
                    .rotateZ(rz).rotateY(ry).rotateX(rx)
                    .scale(sx, sy, sz)
                    .translate(-bone.pivotX(), -bone.pivotY(), -bone.pivotZ());
            pose.deltaModel[auxiliary].set(entry.bindWorld()).mul(entry.bindLocalInverse())
                    .mul(pose.localAnimated[auxiliary])
                    .mul(entry.bindWorldInverse());
            if (entry.parentAuxiliaryIndex() >= 0) {
                pose.chainDelta[auxiliary].set(
                                pose.chainDelta[entry.parentAuxiliaryIndex()])
                        .mul(pose.deltaModel[auxiliary]);
            } else {
                pose.chainDelta[auxiliary].set(pose.deltaModel[auxiliary]);
            }
            Matrix4f sourceDelta = pose.chainDelta[auxiliary];
            int[] relativePath = pose == scratch.heldItemPose
                    ? scratch.heldItemRelativePaths[auxiliary] : null;
            if (relativePath != null) {
                Matrix4f bindRebase = scratch.heldItemBindRebases[auxiliary];
                if (bindRebase == null) {
                    scratch.attachmentDelta.identity();
                } else {
                    scratch.attachmentDelta.set(bindRebase);
                }
                for (int pathIndex : relativePath) {
                    scratch.attachmentDelta.mul(pose.deltaModel[pathIndex]);
                }
                sourceDelta = scratch.attachmentDelta;
            }
            scratch.scaledDelta.identity().scale(
                            horizontalScale, verticalScale, horizontalScale)
                    .mul(sourceDelta)
                    .scale(1.0F / horizontalScale, 1.0F / verticalScale,
                            1.0F / horizontalScale);
            importMatrix(pose.output[auxiliary], scratch.scaledDelta);
        }
    }

    static void fireTimeline(AnimationClip clip, float localTime,
                             ExpressionEngine.Environment environment,
                             Map<String, Float> lastLocalTime) {
        fireTimeline(clip, clip.name(), localTime, environment, lastLocalTime);
    }

    private static void fireTimeline(AnimationClip clip, String timelineKey, float localTime,
                                     ExpressionEngine.Environment environment,
                                     Map<String, Float> lastLocalTime) {
        Float previous = lastLocalTime.put(timelineKey, localTime);
        if (previous == null) {
            fireTimelineRange(clip, Float.NEGATIVE_INFINITY, localTime, environment);
        } else if (localTime >= previous) {
            fireTimelineRange(clip, previous, localTime, environment);
        } else {
            // A loop crosses the end before returning to zero. Preserve that temporal
            // order because official physics timelines commit at the tail and calculate
            // the next step at the head.
            fireTimelineRange(clip, previous, Float.POSITIVE_INFINITY, environment);
            EntityAnimationEnvironment entityEnvironment = entityEnvironment(environment);
            if (entityEnvironment != null) {
                entityEnvironment.stopSoundScope(timelineKey);
            }
            fireTimelineRange(clip, Float.NEGATIVE_INFINITY, localTime, environment);
        }
    }

    private static void fireTimelineRange(AnimationClip clip, float after, float through,
                                          ExpressionEngine.Environment environment) {
        for (AnimationClip.TimelineEvent event : clip.timeline()) {
            if (event.time() > after && event.time() <= through) {
                event.statements().forEach(statement ->
                        ExpressionEngine.compile(statement).evaluate(environment));
            }
        }
        EntityAnimationEnvironment entityEnvironment = entityEnvironment(environment);
        if (entityEnvironment != null) {
            for (AnimationClip.SoundEvent event : clip.soundEffects()) {
                if (event.time() > after && event.time() <= through) {
                    entityEnvironment.playSoundEffect(event.effect());
                }
            }
            for (AnimationClip.ParticleEvent event : clip.particleEffects()) {
                if (event.time() > after && event.time() <= through) {
                    entityEnvironment.playParticleEffect(event.particle(), false);
                }
            }
        }
    }

    private static final class EvaluationScratch {
        private Map<String, String> automaticChannels = Map.of();
        private Set<String> authoredOnlyHoldClips = Set.of();
        private Set<String> authoredOnlyControllerOutputs = Set.of();
        private List<AutomaticAnimationSelector.ActiveClip> builtinProviders = List.of();
        private final Map<String, BuiltinPoseTransition> builtinTransitions = new HashMap<>();
        private final Set<String> sampledBuiltinSlots = new LinkedHashSet<>();
        private final Set<String> sampledBuiltinProviders = new LinkedHashSet<>();
        private BuiltinPoseTransition activeBuiltinTransition;
        private String activeBuiltinChannel = "";
        private MovementPose frameMovement;
        private ItemSwitchPose frameItemSwitch;
        private MountedPose frameMounted;
        private RoulettePose frameRoulette;
        private boolean frameCustomFullBody;
        private PoseScratch frameAuthoredTarget;
        private Set<InteractionHand> framePausedHands = Set.of();
        private double frameElapsed;
        private Map<String, MolangScriptRuntime.Output> scriptOutputs = Map.of();
        private final Map<String, ScriptLayerTransition> scriptTransitions = new HashMap<>();
        private final Set<String> sampledScriptTransitions = new LinkedHashSet<>();
        private final float[][] visibilityScales;
        private final boolean[] hasVisibilityScale;
        private final boolean[] forcedHiddenSubtrees;
        private final float[] effectiveScale;
        private final float[] authoredEffectiveScale;
        private final PoseScratch parallelPose;
        private final PoseScratch wholeModelPose;
        private final PoseScratch heldItemPose;
        @Nullable
        private final PoseScratch authoredPose;
        private final boolean[] replaceEpicFightAnchors;
        private final boolean[] suppressParallelDeltas;
        private final int[] heldItemAnchorJoints;
        private final int[][] heldItemRelativePaths;
        private final Matrix4f[] heldItemBindRebases;
        private final Matrix4f scaledDelta = new Matrix4f();
        private final Matrix4f attachmentDelta = new Matrix4f();
        private final Set<String> hiddenBones = new LinkedHashSet<>();
        private final Set<String> hiddenView = Collections.unmodifiableSet(hiddenBones);
        private final Set<InteractionHand> itemSwitchHands =
                java.util.EnumSet.noneOf(InteractionHand.class);
        private final Set<InteractionHand> ladderItemsInHand =
                java.util.EnumSet.noneOf(InteractionHand.class);
        private final double[] sample = new double[3];
        private final CompiledAnimationTrack.Sampler trackSampler =
                new CompiledAnimationTrack.Sampler();
        private boolean replaceEpicFightPose;
        @Nullable
        private OpenMatrix4f[] fullBodyBlendSource;
        private float fullBodyBlendWeight;
        @Nullable
        private String movementPoseKey;
        private boolean mirrorOrdinaryMainhandBowSwitch;
        private boolean authoredHeadPitch;
        private boolean authoredHeadYaw;
        private boolean naturalLadderPose;
        private boolean suppressHeldItemPose;

        private EvaluationScratch(int visibilityCount, int auxiliaryCount,
                                  boolean hasAuthoredBranches) {
            visibilityScales = new float[visibilityCount][3];
            hasVisibilityScale = new boolean[visibilityCount];
            forcedHiddenSubtrees = new boolean[visibilityCount];
            effectiveScale = new float[visibilityCount];
            authoredEffectiveScale = hasAuthoredBranches ? new float[visibilityCount] : null;
            parallelPose = new PoseScratch(auxiliaryCount);
            wholeModelPose = new PoseScratch(auxiliaryCount);
            heldItemPose = new PoseScratch(auxiliaryCount);
            authoredPose = hasAuthoredBranches ? new PoseScratch(auxiliaryCount) : null;
            replaceEpicFightAnchors = new boolean[auxiliaryCount];
            suppressParallelDeltas = new boolean[auxiliaryCount];
            heldItemAnchorJoints = new int[auxiliaryCount];
            heldItemRelativePaths = new int[auxiliaryCount][];
            heldItemBindRebases = new Matrix4f[auxiliaryCount];
            Arrays.fill(heldItemAnchorJoints, -1);
        }
    }

    private static EntityAnimationEnvironment entityEnvironment(
            ExpressionEngine.Environment environment) {
        if (environment instanceof EntityAnimationEnvironment value) {
            return value;
        }
        if (environment instanceof ControllerVariableEnvironment value) {
            return entityEnvironment(value.delegate);
        }
        if (environment instanceof PoseOnlyEnvironment value) {
            return entityEnvironment(value.delegate);
        }
        return null;
    }

    private static SnapshotExpressionEnvironment snapshotEnvironment(
            ExpressionEngine.Environment environment) {
        if (environment instanceof SnapshotExpressionEnvironment value) {
            return value;
        }
        if (environment instanceof ControllerVariableEnvironment value) {
            return snapshotEnvironment(value.delegate);
        }
        if (environment instanceof PoseOnlyEnvironment value) {
            return snapshotEnvironment(value.delegate);
        }
        return null;
    }

    private List<ClipProgram> compileParallelClips(Map<String, AnimationClip> animations,
                                                   Map<String, Integer> visibilityByName) {
        List<AnimationClip> ordered = animations.values().stream()
                .filter(clip -> clip.name().startsWith("pre_parallel")
                        || clip.name().startsWith("parallel"))
                .sorted(Comparator.comparing((AnimationClip clip) ->
                                clip.name().startsWith("pre_parallel") ? 0 : 1)
                        .thenComparing(AnimationClip::name))
                .toList();
        List<ClipProgram> result = new ArrayList<>();
        for (AnimationClip clip : ordered) {
            List<BoneProgram> bones = new ArrayList<>();
            clip.boneTracks().forEach((name, tracks) -> {
                // Official models also use non-geometry "molang" bones as ordered
                // expression runners. Retain them, but never give them a pose index.
                bones.add(boneProgram(name, tracks, visibilityByName));
            });
            if (!bones.isEmpty() || !clip.timeline().isEmpty()
                    || !clip.soundEffects().isEmpty() || !clip.particleEffects().isEmpty()) {
                result.add(clipProgram(clip, bones));
            }
        }
        return List.copyOf(result);
    }

    private Map<String, ClipProgram> compileBaseNonParallelClips(
            Map<String, AnimationClip> animations, Map<String, Integer> visibilityByName) {
        Map<String, ClipProgram> result = new LinkedHashMap<>(Math.max(16, animations.size() * 2));
        for (AnimationClip clip : animations.values()) {
            String name = normalize(clip.name());
            if (name.startsWith("pre_parallel") || name.startsWith("parallel")
                    || result.containsKey(name)) {
                continue;
            }
            ClipProgram program = compileClip(clip, visibilityByName);
            if (program != null) {
                result.put(name, program);
            }
        }
        return result;
    }

    private Map<String, ClipProgram> compileAutomaticClips(
            Map<String, ClipProgram> nonParallelBaseClips) {
        Map<String, ClipProgram> result = new HashMap<>(Math.max(16, nonParallelBaseClips.size() * 2));
        for (Map.Entry<String, ClipProgram> entry : nonParallelBaseClips.entrySet()) {
            String name = entry.getKey();
            if (!BedrockAnimationParser.isAutomatic(name)) {
                continue;
            }
            ClipProgram program = entry.getValue();
            AnimationClip clip = program.clip();
            Set<String> replacementRoots = customHeldItems.replacementRoots(name);
            Set<String> epicItemEffectRoots = customHeldItems.epicItemEffectRoots(name);
            if (!replacementRoots.isEmpty()) {
                Set<Integer> propIndices = replacementIndices(
                        clip, replacementRoots, false);
                Map<Integer, HeldAttachment> attachments = heldPropAttachments(
                        replacementRoots, customHeldItems.replacementHand(name));
                program = withReplacementIndices(program,
                        attachments.keySet(), propIndices, attachments);
            } else if (!epicItemEffectRoots.isEmpty()) {
                Map<Integer, HeldAttachment> attachments =
                        epicBowEffectAttachments(epicItemEffectRoots);
                if (!attachments.isEmpty()) {
                    // This geometry augments Epic Fight's retained bow. It needs the
                    // left Tool seam, but it must not suppress the item or body pose.
                    // Suppress only its separate pre_parallel matrix so the use clip's
                    // visible scale is not multiplied by the initialization scale zero.
                    program = withReplacementIndices(program,
                            attachments.keySet(), attachments.keySet(), attachments);
                }
            }
            result.put(name, program);
        }
        return Map.copyOf(result);
    }

    private Map<String, ClipProgram> compileRouletteClips(
            Map<String, ClipProgram> nonParallelBaseClips) {
        Map<String, ClipProgram> result = new HashMap<>();
        for (Map.Entry<String, ClipProgram> entry : nonParallelBaseClips.entrySet()) {
            ClipProgram program = entry.getValue();
            if (!BedrockAnimationParser.isAutomatic(program.clip().name())) {
                result.put(entry.getKey(), program);
            }
        }
        return Map.copyOf(result);
    }

    private Map<String, ClipProgram> compileControllerClips(
            Map<String, ClipProgram> nonParallelBaseClips) {
        Set<String> allRoots = customHeldItems.allReplacementRoots();
        if (allRoots.isEmpty()) {
            return Map.copyOf(nonParallelBaseClips);
        }
        Map<String, GeometryDocument.Bone> resolvedRoots = new LinkedHashMap<>();
        for (String candidate : allRoots) {
            AuxiliaryBoneLayout.Entry root = layout.entryForBoneName(candidate);
            if (root != null) {
                resolvedRoots.put(candidate, root.bone());
            }
        }
        if (resolvedRoots.isEmpty()) {
            return Map.copyOf(nonParallelBaseClips);
        }
        Map<String, ClipProgram> result = new HashMap<>(Math.max(16, nonParallelBaseClips.size() * 2));
        for (Map.Entry<String, ClipProgram> entry : nonParallelBaseClips.entrySet()) {
            ClipProgram program = entry.getValue();
            AnimationClip clip = program.clip();
            Set<String> replacementRoots = affectedReplacementRoots(clip, resolvedRoots);
            if (!replacementRoots.isEmpty()) {
                Set<Integer> propIndices = replacementIndices(
                        clip, replacementRoots, false);
                program = withReplacementIndices(
                        program, propIndices, propIndices, Map.of());
            }
            result.put(entry.getKey(), program);
        }
        return Map.copyOf(result);
    }

    private Set<String> affectedReplacementRoots(
            AnimationClip clip, Map<String, GeometryDocument.Bone> resolvedRoots) {
        Set<GeometryDocument.Bone> tracked = Collections.newSetFromMap(
                new IdentityHashMap<>());
        for (String name : clip.boneTracks().keySet()) {
            AuxiliaryBoneLayout.Entry entry = layout.entryForBoneName(name);
            if (entry != null) {
                tracked.add(entry.bone());
            }
        }
        if (tracked.isEmpty()) {
            return Set.of();
        }
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (Map.Entry<String, GeometryDocument.Bone> candidate : resolvedRoots.entrySet()) {
            GeometryDocument.Bone rootBone = candidate.getValue();
            for (GeometryDocument.Bone trackedBone : tracked) {
                if (isAncestor(trackedBone, rootBone)
                        || isAncestor(rootBone, trackedBone)) {
                    result.add(candidate.getKey());
                    break;
                }
            }
        }
        return result.isEmpty() ? Set.of() : Set.copyOf(result);
    }

    private static boolean isAncestor(GeometryDocument.Bone ancestor,
                                      GeometryDocument.Bone bone) {
        for (GeometryDocument.Bone current = bone; current != null;
             current = current.parent()) {
            if (current == ancestor) {
                return true;
            }
        }
        return false;
    }

    private ClipProgram compileClip(AnimationClip clip,
                                    Map<String, Integer> visibilityByName) {
        List<BoneProgram> bones = new ArrayList<>();
        clip.boneTracks().forEach((name, tracks) ->
                bones.add(boneProgram(name, tracks, visibilityByName)));
        return bones.isEmpty() && clip.timeline().isEmpty() && clip.soundEffects().isEmpty()
                && clip.particleEffects().isEmpty()
                ? null
                : clipProgram(clip, bones);
    }

    private BoneProgram boneProgram(
            String name, AnimationClip.BoneTracks tracks,
            Map<String, Integer> visibilityByName) {
        String normalized = normalize(name);
        Integer visibility = visibilityByName.get(normalized);
        AuxiliaryBoneLayout.Entry pose = layout.entryForBoneName(name);
        String mirroredName = mirroredBoneName(normalized);
        Integer mirroredVisibility = mirroredName == null
                ? visibility : visibilityByName.get(mirroredName);
        AuxiliaryBoneLayout.Entry mirroredPose = mirroredName == null
                ? pose : layout.entryForBoneName(mirroredName);
        boolean authoredPose = pose != null
                && layout.rigBindings().usesAuthoredPose(pose.bone());
        boolean majorControl = pose != null && !authoredPose
                && HumanoidRig.isMajorBone(pose.bone());
        int anchorJoint = pose == null ? -1 : pose.anchorJoint();
        return new BoneProgram(
                visibility == null ? -1 : visibility,
                pose == null ? -1 : pose.auxiliaryIndex(),
                mirroredVisibility == null ? -1 : mirroredVisibility,
                mirroredPose == null ? -1 : mirroredPose.auxiliaryIndex(),
                majorControl && (anchorJoint == HumanoidRig.LEFT_ARM
                        || anchorJoint == HumanoidRig.LEFT_HAND),
                majorControl && (anchorJoint == HumanoidRig.RIGHT_ARM
                        || anchorJoint == HumanoidRig.RIGHT_HAND),
                pose != null && epicFightPoseControls.contains(pose.bone()),
                authoredPose,
                pose != null && layout.rigBindings().influencesAuthoredPose(pose.bone()),
                tracks,
                CompiledAnimationTrack.compile(tracks.rotation()),
                CompiledAnimationTrack.compile(tracks.position()),
                CompiledAnimationTrack.compile(tracks.scale()));
    }

    private static Set<GeometryDocument.Bone> epicFightPoseControls(
            AuxiliaryBoneLayout layout) {
        Set<GeometryDocument.Bone> result = Collections.newSetFromMap(
                new IdentityHashMap<>());
        for (AuxiliaryBoneLayout.Entry entry : layout.entries()) {
            if (!HumanoidRig.isMajorBone(entry.bone())) {
                continue;
            }
            for (GeometryDocument.Bone bone = entry.bone(); bone != null;
                 bone = bone.parent()) {
                result.add(bone);
            }
        }
        return Collections.unmodifiableSet(result);
    }

    private ClipProgram clipProgram(AnimationClip clip, List<BoneProgram> bones) {
        Set<Integer> variables = new LinkedHashSet<>();
        Set<Integer> queries = new LinkedHashSet<>();
        boolean[] safe = {clip.timeline().isEmpty()
                && clip.particleEffects().stream().allMatch(event ->
                event.particle().preEffectScript().isBlank())};
        collect(clip.blendWeight().compiledExpression(), variables, queries, safe);
        for (BoneProgram bone : bones) {
            collect(bone.tracks().rotation(), variables, queries, safe);
            collect(bone.tracks().position(), variables, queries, safe);
            collect(bone.tracks().scale(), variables, queries, safe);
        }
        boolean authoredHeadPitch = bones.stream()
                .filter(bone -> headControlAuxiliaryIndices.contains(
                        bone.auxiliaryIndex()))
                .map(bone -> bone.tracks().rotation())
                .anyMatch(track -> trackUsesQuery(
                        track, 0, HEAD_PITCH_QUERIES));
        boolean authoredHeadYaw = bones.stream()
                .filter(bone -> headControlAuxiliaryIndices.contains(
                        bone.auxiliaryIndex()))
                .map(bone -> bone.tracks().rotation())
                .anyMatch(track -> trackUsesQuery(
                        track, 1, HEAD_YAW_QUERIES));
        boolean authoredLeftArmPose = bones.stream().anyMatch(bone ->
                bone.leftArmControl() && hasPoseTrack(bone.tracks()));
        boolean authoredRightArmPose = bones.stream().anyMatch(bone ->
                bone.rightArmControl() && hasPoseTrack(bone.tracks()));
        return new ClipProgram(clip, duration(clip), itemSwitchDuration(bones),
                List.copyOf(bones),
                Set.copyOf(variables), Set.copyOf(queries), safe[0],
                authoredHeadPitch, authoredHeadYaw,
                authoredLeftArmPose, authoredRightArmPose,
                Set.of(), Set.of(), Map.of());
    }

    private static boolean hasPoseTrack(AnimationClip.BoneTracks tracks) {
        return tracks.rotation() != null || tracks.position() != null;
    }

    private static ClipProgram withReplacementIndices(ClipProgram program,
                                                       Set<Integer> indices,
                                                       Set<Integer> propIndices,
                                                       Map<Integer, HeldAttachment> attachments) {
        return new ClipProgram(program.clip(), program.duration(),
                program.itemSwitchDuration(), program.bones(),
                program.variableSlots(), program.querySlots(), program.asyncSafe(),
                program.authoredHeadPitch(), program.authoredHeadYaw(),
                program.authoredLeftArmPose(), program.authoredRightArmPose(),
                Set.copyOf(indices), Set.copyOf(propIndices), Map.copyOf(attachments));
    }

    /**
     * Attaches a model-authored prop to Epic Fight's live Tool joint while retaining only
     * the YSM animation authored below the corresponding hand control. Arm and forearm
     * tracks must not be applied a second time behind Epic Fight's combat pose.
     */
    private Map<Integer, HeldAttachment> heldPropAttachments(
            Set<String> propRoots, InteractionHand hand) {
        int toolJoint = hand == InteractionHand.OFF_HAND
                ? HumanoidRig.LEFT_TOOL : HumanoidRig.RIGHT_TOOL;
        return heldAttachments(propRoots, toolJoint, false);
    }

    /** Epic Fight renders two-handed bows from its off-hand (left Tool) correction. */
    private Map<Integer, HeldAttachment> epicBowEffectAttachments(Set<String> effectRoots) {
        return heldAttachments(effectRoots, HumanoidRig.LEFT_TOOL, true);
    }

    private Map<Integer, HeldAttachment> heldAttachments(
            Set<String> roots, int toolJoint, boolean rebaseBindPosition) {
        Map<Integer, HeldAttachment> result = new java.util.LinkedHashMap<>();
        for (String rootName : roots) {
            AuxiliaryBoneLayout.Entry root = layout.entryForBoneName(rootName);
            if (root == null) {
                continue;
            }
            Matrix4f bindRebase = rebaseBindPosition
                    ? attachmentBindRebase(toolJointForAnchor(root.anchorJoint()), toolJoint)
                    : new Matrix4f();
            if (bindRebase == null) {
                // Without both official model pivots, retaining the authored hand seam
                // is safer than moving an effect through an arbitrary identity Tool pose.
                continue;
            }
            GeometryDocument.Bone seam = nearestMajorAncestor(root.bone());
            AuxiliaryBoneLayout.Entry seamEntry = seam == null
                    ? null : layout.entryForBoneName(seam.name());
            int seamIndex = seamEntry == null ? -1 : seamEntry.auxiliaryIndex();
            for (AuxiliaryBoneLayout.Entry entry : layout.entries()) {
                if (isAncestor(root.bone(), entry.bone())) {
                    result.put(entry.auxiliaryIndex(),
                            new HeldAttachment(toolJoint,
                                    relativePath(seamIndex, entry.auxiliaryIndex()),
                                    bindRebase));
                }
            }
        }
        return Map.copyOf(result);
    }

    private static int toolJointForAnchor(int joint) {
        return joint == HumanoidRig.RIGHT_HAND ? HumanoidRig.RIGHT_TOOL
                : joint == HumanoidRig.LEFT_HAND ? HumanoidRig.LEFT_TOOL : joint;
    }

    @Nullable
    private Matrix4f attachmentBindRebase(int sourceJoint, int targetJoint) {
        Vector3f source = layout.jointPivot(sourceJoint);
        Vector3f target = layout.jointPivot(targetJoint);
        if (source == null || target == null) {
            return null;
        }
        float x = (target.x() - source.x()) / horizontalScale;
        float y = (target.y() - source.y()) / verticalScale;
        float z = (target.z() - source.z()) / horizontalScale;
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
            return null;
        }
        return new Matrix4f().translation(x, y, z);
    }

    /** Parent-first auxiliary path after the seam, including the selected entry. */
    private int[] relativePath(int seamIndex, int auxiliaryIndex) {
        ArrayDeque<Integer> reversed = new ArrayDeque<>();
        int current = auxiliaryIndex;
        while (current >= 0 && current != seamIndex) {
            reversed.push(current);
            current = layout.entries().get(current).parentAuxiliaryIndex();
        }
        if (seamIndex >= 0 && current != seamIndex) {
            return new int[]{auxiliaryIndex};
        }
        int[] result = new int[reversed.size()];
        int index = 0;
        while (!reversed.isEmpty()) {
            result[index++] = reversed.pop();
        }
        return result;
    }

    private static GeometryDocument.Bone nearestMajorAncestor(
            GeometryDocument.Bone bone) {
        for (GeometryDocument.Bone parent = bone.parent(); parent != null;
             parent = parent.parent()) {
            if (HumanoidRig.isMajorBone(parent)) {
                return parent;
            }
        }
        return null;
    }

    private Set<Integer> replacementIndices(AnimationClip clip, Set<String> propRoots,
                                            boolean includeTrackedBody) {
        Set<GeometryDocument.Bone> roots = Collections.newSetFromMap(
                new IdentityHashMap<>());
        for (String root : propRoots) {
            AuxiliaryBoneLayout.Entry entry = layout.entryForBoneName(root);
            if (entry != null) {
                roots.add(entry.bone());
            }
        }
        if (includeTrackedBody) {
            for (String name : clip.boneTracks().keySet()) {
                AuxiliaryBoneLayout.Entry entry = layout.entryForBoneName(name);
                if (entry != null && HumanoidRig.isMajorBone(entry.bone())) {
                    roots.add(entry.bone());
                }
            }
        }
        LinkedHashSet<Integer> result = new LinkedHashSet<>();
        for (AuxiliaryBoneLayout.Entry entry : layout.entries()) {
            if (hasAncestor(entry.bone(), roots)) {
                result.add(entry.auxiliaryIndex());
            }
        }
        return Set.copyOf(result);
    }

    private static boolean hasAncestor(GeometryDocument.Bone bone,
                                       Set<GeometryDocument.Bone> ancestors) {
        for (GeometryDocument.Bone current = bone; current != null;
             current = current.parent()) {
            if (ancestors.contains(current)) {
                return true;
            }
        }
        return false;
    }

    private static void collect(AnimationClip.Track track, Set<Integer> variables,
                                Set<Integer> queries, boolean[] safe) {
        if (track == null) {
            return;
        }
        for (AnimationClip.Keyframe keyframe : track.keyframes()) {
            collect(keyframe.value(), variables, queries, safe);
            collect(keyframe.incomingValue(), variables, queries, safe);
        }
    }

    private static void collect(AnimationClip.VectorValue value, Set<Integer> variables,
                                Set<Integer> queries, boolean[] safe) {
        if (value == null) {
            return;
        }
        for (int axis = 0; axis < 3; axis++) {
            collect(value.compiledExpression(axis), variables, queries, safe);
        }
    }

    private static void collect(ExpressionEngine.Expression expression,
                                Set<Integer> variables,
                                Set<Integer> queries, boolean[] safe) {
        if (expression == null) {
            return;
        }
        ExpressionEngine.Dependencies dependencies = expression.dependencies();
        variables.addAll(dependencies.variableSlots());
        queries.addAll(dependencies.querySlots());
        if (dependencies.writesVariables() || dependencies.hasTextArguments()
                || dependencies.functions().stream().anyMatch(
                function -> !asyncFunction(function))) {
            safe[0] = false;
        }
    }

    private static boolean asyncFunction(String function) {
        if (function.equals("ysm.perlin_noise")) {
            return true;
        }
        return function.startsWith("math.")
                && !function.equals("math.random")
                && !function.equals("math.randomi")
                && !function.equals("math.random_integer")
                && !function.equals("math.die_roll")
                && !function.equals("math.die_roll_integer")
                && !function.equals("math.roll")
                && !function.equals("math.rolli");
    }

    private ClipProgram rouletteClip(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        ClipProgram direct = rouletteClips.get(normalize(name));
        if (direct != null) {
            return direct;
        }
        int separator = name.lastIndexOf('.');
        return separator < 0 ? null
                : rouletteClips.get(normalize(name.substring(separator + 1)));
    }

    private static float duration(AnimationClip clip) {
        float result = clip.duration();
        for (AnimationClip.BoneTracks tracks : clip.boneTracks().values()) {
            result = Math.max(result, lastTime(tracks.rotation()));
            result = Math.max(result, lastTime(tracks.position()));
            result = Math.max(result, lastTime(tracks.scale()));
        }
        for (AnimationClip.TimelineEvent event : clip.timeline()) {
            result = Math.max(result, event.time());
        }
        for (AnimationClip.SoundEvent event : clip.soundEffects()) {
            result = Math.max(result, event.time());
        }
        for (AnimationClip.ParticleEvent event : clip.particleEffects()) {
            result = Math.max(result, event.time());
        }
        return result;
    }

    /**
     * End of the authored transition on bones normally owned by Epic Fight. Model
     * packs commonly declare a 1000-second HOLD clip only to freeze its last frame;
     * using that declared duration would revoke Epic Fight pose ownership for minutes.
     */
    private static float itemSwitchDuration(List<BoneProgram> bones) {
        float result = 0.0F;
        for (BoneProgram bone : bones) {
            if (!bone.epicFightOwned() || bone.authoredPose()) {
                continue;
            }
            result = Math.max(result, lastTime(bone.tracks().rotation()));
            result = Math.max(result, lastTime(bone.tracks().position()));
            result = Math.max(result, lastTime(bone.tracks().scale()));
        }
        return result;
    }

    private static float lastTime(AnimationClip.Track track) {
        return track == null || track.keyframes().isEmpty() ? 0.0F
                : track.keyframes().get(track.keyframes().size() - 1).time();
    }

    private static float localTime(ClipProgram program, double elapsed) {
        return program.duration() <= EPSILON ? (float) elapsed
                : (float) (elapsed % program.duration());
    }

    private static float rouletteTime(ClipProgram program, double elapsed) {
        if (program.duration() <= EPSILON) {
            return (float) elapsed;
        }
        return switch (program.clip().playback()) {
            case REPEAT -> (float) (elapsed % program.duration());
            case ONCE -> elapsed <= program.duration() ? (float) elapsed : -1.0F;
            case HOLD_LAST_FRAME -> (float) Math.min(elapsed, program.duration());
        };
    }

    private static float automaticTime(ClipProgram program, double elapsed) {
        if (ModAnimationClips.type(program.clip().name()) != null) {
            return modAnimationTime(program, elapsed);
        }
        if (program.duration() <= EPSILON) {
            return 0.0F;
        }
        return switch (program.clip().playback()) {
            case REPEAT -> (float) (elapsed % program.duration());
            case ONCE -> elapsed <= program.duration() ? (float) elapsed : -1.0F;
            case HOLD_LAST_FRAME -> (float) Math.min(elapsed, program.duration());
        };
    }

    /**
     * Official YSM keeps the selected automatic locomotion state alive until the
     * entity changes state. Some built-in locomotion clips (including 05_magical's
     * run) omit Bedrock's loop flag even though the main-state player cycles them.
     */
    private static float movementTime(ClipProgram program, double elapsed) {
        // Native generation owns restart; ONCE clips hold their endpoint until
        // that native action retires instead of starting over every clip duration.
        if (ModAnimationClips.type(program.clip().name()) != null) {
            return modAnimationTime(program, elapsed);
        }
        if (program.duration() <= EPSILON) {
            return 0.0F;
        }
        return program.clip().playback() == AnimationClip.Playback.HOLD_LAST_FRAME
                ? (float) Math.min(elapsed, program.duration())
                : (float) (elapsed % program.duration());
    }

    private static float modAnimationTime(ClipProgram program, double elapsed) {
        // Expression-only native animations (e.g. hanging sway) intentionally have
        // no declared duration, but their q.anim_time must still follow the animator.
        return program.duration() <= EPSILON ? (float) elapsed
                : program.clip().playback() == AnimationClip.Playback.REPEAT
                ? (float) (elapsed % program.duration())
                : (float) Math.min(elapsed, program.duration());
    }

    private static float controllerTime(ClipProgram program, double elapsed) {
        if (program.duration() <= EPSILON) {
            return 0.0F;
        }
        return program.clip().playback() == AnimationClip.Playback.REPEAT
                ? (float) (elapsed % program.duration())
                : (float) Math.min(elapsed, program.duration());
    }

    private void sample(CompiledAnimationTrack track, float time,
                        ExpressionEngine.Environment environment, double[] target,
                        EvaluationScratch scratch) {
        scratch.trackSampler.sample(track, time, environment, target);
    }

    private static double evaluate(AnimationClip.ScalarValue value,
                                   ExpressionEngine.Environment environment) {
        return value.expression() == null ? value.constant()
                : value.compiledExpression().evaluate(environment);
    }

    private static List<VisibilityBone> visibilityBones(
            GeometryDocument geometry, AuxiliaryBoneLayout layout) {
        List<VisibilityBone> result = new ArrayList<>();
        ArrayDeque<VisibilityVisit> pending = new ArrayDeque<>();
        List<GeometryDocument.Bone> roots = geometry.roots();
        for (int index = roots.size() - 1; index >= 0; index--) {
            pending.push(new VisibilityVisit(roots.get(index), -1));
        }
        while (!pending.isEmpty()) {
            VisibilityVisit visit = pending.pop();
            int ownIndex = result.size();
            AuxiliaryBoneLayout.Entry entry = layout.entryForBoneName(visit.bone().name());
            result.add(new VisibilityBone(visit.bone(), visit.parentIndex(),
                    entry == null ? -1 : entry.auxiliaryIndex(),
                    layout.rigBindings().usesAuthoredPose(visit.bone())));
            List<GeometryDocument.Bone> children = visit.bone().children();
            for (int index = children.size() - 1; index >= 0; index--) {
                pending.push(new VisibilityVisit(children.get(index), ownIndex));
            }
        }
        return List.copyOf(result);
    }

    private static Matrix4f[] matrices(int count) {
        Matrix4f[] result = new Matrix4f[count];
        Arrays.setAll(result, ignored -> new Matrix4f());
        return result;
    }

    private static OpenMatrix4f[] openMatrices(int count) {
        OpenMatrix4f[] result = new OpenMatrix4f[count];
        Arrays.setAll(result, ignored -> new OpenMatrix4f());
        return result;
    }

    private static void importMatrix(OpenMatrix4f target, Matrix4f source) {
        target.m00 = source.m00();
        target.m01 = source.m01();
        target.m02 = source.m02();
        target.m03 = source.m03();
        target.m10 = source.m10();
        target.m11 = source.m11();
        target.m12 = source.m12();
        target.m13 = source.m13();
        target.m20 = source.m20();
        target.m21 = source.m21();
        target.m22 = source.m22();
        target.m23 = source.m23();
        target.m30 = source.m30();
        target.m31 = source.m31();
        target.m32 = source.m32();
        target.m33 = source.m33();
    }

    private static float finite(double value, float fallback) {
        return Double.isFinite(value) && Math.abs(value) <= Float.MAX_VALUE
                ? (float) value : fallback;
    }

    private static float radians(float degrees) {
        return (float) Math.toRadians(degrees);
    }

    private static float shortestRadians(float value) {
        float full = (float) (Math.PI * 2.0D);
        float wrapped = value % full;
        if (wrapped > Math.PI) {
            wrapped -= full;
        } else if (wrapped < -Math.PI) {
            wrapped += full;
        }
        return wrapped;
    }

    private static float positiveScale(float value) {
        return Float.isFinite(value) && value > EPSILON ? value : 1.0F;
    }

    private static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    /**
     * Returns the opposite side's conventional YSM bone name. A missing counterpart
     * remains missing instead of redirecting a right-side track back onto the right
     * joint; that fail-closed behavior prevents a partially mirrored limb.
     */
    @Nullable
    private static String mirroredBoneName(String normalizedName) {
        if (normalizedName == null || normalizedName.isEmpty()) {
            return null;
        }
        boolean right = normalizedName.contains("right");
        boolean left = normalizedName.contains("left");
        if (!right && !left) {
            return null;
        }
        return normalizedName.replace("right", "#ysm_mirror_side#")
                .replace("left", "right")
                .replace("#ysm_mirror_side#", "left");
    }

    static boolean isWholeModelMountedClip(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String normalized = normalize(name);
        return WHOLE_MODEL_MOUNTED_STATES.contains(normalized)
                || normalized.startsWith("vehicle:")
                || normalized.startsWith("vehicle$")
                || normalized.startsWith("vehicle#");
    }

    private static final class RuntimeState {
        private final boolean preview;
        private final Map<Integer, Double> variables = new HashMap<>();
        private final Set<Integer> assigned = new java.util.HashSet<>();
        private final Map<String, Float> lastLocalTime = new HashMap<>();
        private final EntityAnimationEnvironment environment;
        private final MolangScriptRuntime scripts;
        private final Map<String, MolangScriptRuntime.Output> scriptOutputs = new LinkedHashMap<>();
        private Set<String> enabledScriptOutputs = Set.of();
        private BoneQuerySnapshot displayedBoneQueries = BoneQuerySnapshot.EMPTY;
        private double boneQuerySampledAt = Double.NEGATIVE_INFINITY;
        private final EvaluationScratch scratch;
        private final AutomaticAnimationSelector.State automaticState =
                new AutomaticAnimationSelector.State();
        private final AnimationControllerProgram.RuntimeState controllerState =
                new AnimationControllerProgram.RuntimeState();
        private final AnimationEvaluationRateLimiter<EvaluationContext> evaluationLimiter =
                new AnimationEvaluationRateLimiter<>();
        private double startedAt;
        private double lastNow = -1.0D;
        private int lastTickCount = Integer.MIN_VALUE;
        private int lastRenderTick = Integer.MIN_VALUE;
        private String rouletteAnimation = "";
        private long rouletteGeneration = Long.MIN_VALUE;
        private String rouletteClip = "";
        private String reportedRoulette = "";
        private boolean rouletteSoundOutputEnabled;
        private double rouletteStartedAt;
        private boolean rouletteStopSent;
        private Frame publishedFrame;
        private EvaluationScratch publishedScratch;
        private EvaluationScratch spareWorkerScratch;
        private CompletableFuture<AsyncResult> pendingEvaluation;
        private double lastScheduledAt = Double.NEGATIVE_INFINITY;
        private FullBodyObservation fullBodyObservation;
        private FullBodyEnding fullBodyEnding;
        private final PoseLayerSnapshot fullBodyActionSnapshot;
        private final FullBodyCompositeSnapshot fullBodyCompositeSnapshot;
        private String fullBodyActionSnapshotClip = "";
        private final FullBodySwingState fullBodySwingState =
                new FullBodySwingState();
        private final ItemSwitchState itemSwitchState = new ItemSwitchState();
        private Set<InteractionHand> fullBodyInputHands = Set.of();
        private Set<InteractionHand> attackSoundRouteHands = Set.of();
        private String reportedFullBody = "";

        private RuntimeState(LivingEntity entity, String modelId,
                             Map<String, String> functions,
                             Map<String, MolangScriptRuntime.Clip> clips,
                             EvaluationScratch scratch, boolean preview) {
            this.preview = preview;
            environment = new EntityAnimationEnvironment(entity, variables, assigned, modelId, preview);
            scripts = new MolangScriptRuntime(functions, clips);
            environment.scripts(scripts);
            if (!preview && !scripts.isEmpty()) ClientScriptEvents.bind(entity, modelId, scripts);
            this.scratch = scratch;
            fullBodyActionSnapshot = new PoseLayerSnapshot(
                    scratch.wholeModelPose.positions.length,
                    scratch.visibilityScales.length);
            fullBodyCompositeSnapshot = new FullBodyCompositeSnapshot(
                    scratch.wholeModelPose.positions.length);
            startedAt = (entity.tickCount + Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false)) / 20.0D;
        }

        private void reset(double now) {
            if (pendingEvaluation != null) {
                pendingEvaluation.cancel(false);
                pendingEvaluation = null;
            }
            variables.clear();
            assigned.clear();
            environment.reset();
            scriptOutputs.clear();
            enabledScriptOutputs = Set.of();
            scratch.scriptTransitions.clear();
            scratch.builtinTransitions.clear();
            displayedBoneQueries = BoneQuerySnapshot.EMPTY;
            boneQuerySampledAt = Double.NEGATIVE_INFINITY;
            automaticState.reset();
            controllerState.reset();
            evaluationLimiter.reset();
            lastLocalTime.clear();
            startedAt = now;
            lastNow = -1.0D;
            lastTickCount = Integer.MIN_VALUE;
            lastRenderTick = Integer.MIN_VALUE;
            rouletteAnimation = "";
            rouletteGeneration = Long.MIN_VALUE;
            rouletteClip = "";
            reportedRoulette = "";
            rouletteSoundOutputEnabled = false;
            rouletteStartedAt = now;
            rouletteStopSent = false;
            publishedFrame = null;
            publishedScratch = null;
            spareWorkerScratch = null;
            lastScheduledAt = Double.NEGATIVE_INFINITY;
            fullBodyObservation = null;
            fullBodyEnding = null;
            fullBodyActionSnapshot.reset();
            fullBodyCompositeSnapshot.reset();
            fullBodyActionSnapshotClip = "";
            fullBodySwingState.reset();
            itemSwitchState.reset();
            fullBodyInputHands = Set.of();
            attackSoundRouteHands = Set.of();
            reportedFullBody = "";
        }

        private void restrictFullBodyHands(Set<InteractionHand> enabledHands) {
            boolean disabled = fullBodyObservation != null
                    && !enabledHands.contains(fullBodyObservation.hand())
                    || fullBodyEnding != null
                    && !enabledHands.contains(fullBodyEnding.hand())
                    || fullBodySwingState.playback != null
                    && !enabledHands.contains(fullBodySwingState.playback.hand());
            if (!disabled) {
                return;
            }
            fullBodyObservation = null;
            fullBodyEnding = null;
            fullBodyActionSnapshot.reset();
            fullBodyCompositeSnapshot.reset();
            fullBodyActionSnapshotClip = "";
            fullBodySwingState.reset();
            fullBodyInputHands = Set.of();
        }

        private void reportFullBody(
                LivingEntity entity,
                List<AutomaticAnimationSelector.ActiveClip> automatic,
                @Nullable FullBodyEnding ending,
                Set<InteractionHand> hands,
                float partialTick,
                @Nullable Float visualFacingYaw,
                @Nullable Float epicModelYaw) {
            boolean active = !hands.isEmpty() || ending != null;
            String clips = active ? automatic.stream()
                    .map(AutomaticAnimationSelector.ActiveClip::name)
                    .toList().toString() : "";
            String endingName = ending == null ? "" : ending.active().name();
            String signature = active
                    ? clips + '|' + endingName + '|' + hands : "";
            if (signature.equals(reportedFullBody)) {
                return;
            }
            boolean wasActive = !reportedFullBody.isEmpty();
            reportedFullBody = signature;
            if (!active) {
                if (wasActive) {
                    CompatMod.LOG.debug(
                            "YSM-EF Compat: custom full-body bow pose ended for '{}'",
                            entity.getScoreboardName());
                }
                return;
            }
            CompatMod.LOG.debug(
                    "YSM-EF Compat: custom full-body bow pose player='{}' clips={} hands={} ending='{}' savedActionPose={} visualYaw={} epicModelYaw={} relativeYaw={} bodyYaw={} headYaw={} viewYaw={}",
                    entity.getScoreboardName(), clips, hands, endingName,
                    ending != null && ending.snapshot() != null,
                    visualFacingYaw,
                    epicModelYaw,
                    visualFacingYaw == null || epicModelYaw == null
                            ? null : EntityAnimationEnvironment.customBowRelativeHeadYaw(
                            entity.getYRot(), visualFacingYaw,
                            entity instanceof net.minecraft.client.player.LocalPlayer,
                            epicModelYaw),
                    Mth.rotLerp(partialTick, entity.yBodyRotO, entity.yBodyRot),
                    Mth.rotLerp(partialTick, entity.yHeadRotO, entity.yHeadRot),
                    entity.getViewYRot(partialTick));
        }

        private void prepareAutomaticTimelines(
                List<AutomaticAnimationSelector.ActiveClip> active,
                Set<String> automaticNames) {
            Set<String> activeNames = new java.util.HashSet<>();
            for (AutomaticAnimationSelector.ActiveClip clip : active) {
                activeNames.add(clip.name());
            }
            lastLocalTime.keySet().removeIf(name -> {
                boolean removed = automaticNames.contains(normalize(name))
                        && !activeNames.contains(normalize(name));
                if (removed) {
                    environment.stopSoundScope(name);
                }
                return removed;
            });
        }

        private void prepareControllerTimelines(Set<String> activeKeys) {
            lastLocalTime.keySet().removeIf(name -> {
                boolean removed = (name.startsWith("controller/") || name.startsWith("script/"))
                        && !activeKeys.contains(name);
                if (removed) {
                    environment.stopSoundScope(name);
                    environment.stopParticleScope(name);
                }
                return removed;
            });
        }

        private void silenceTimeline(String key, float elapsed) {
            environment.stopSoundScope(key);
            environment.stopParticleScope(key);
            lastLocalTime.put(key, elapsed);
        }

        private void reportRoulette(LivingEntity entity,
                                    OfficialRoamingVariables.RouletteState state,
                                    boolean available) {
            String name = state.playing() ? state.animationName() : "";
            if (name.equals(reportedRoulette)) {
                return;
            }
            reportedRoulette = name;
            if (name.isEmpty()) {
                return;
            }
            if (available) {
                CompatMod.LOG.info(
                        "YSM-EF Compat: applying YSM roulette animation '{}' for {}",
                        name, entity.getScoreboardName());
            } else {
                CompatMod.LOG.warn(
                        "YSM-EF Compat: YSM roulette animation '{}' is not retained for {}",
                        name, entity.getScoreboardName());
            }
        }

        private double rouletteElapsed(OfficialRoamingVariables.RouletteState state,
                                       double now) {
            String name = state.playing() ? state.animationName() : "";
            if (name.isBlank()) {
                clearRouletteTimeline();
                rouletteAnimation = "";
                rouletteGeneration = state.generation();
                rouletteStartedAt = now;
                rouletteStopSent = false;
                return -1.0D;
            }
            if (rouletteTimelineChanged(
                    rouletteAnimation, rouletteGeneration, state)) {
                clearRouletteTimeline();
                rouletteAnimation = name;
                rouletteGeneration = state.generation();
                rouletteStartedAt = now;
                rouletteStopSent = false;
            }
            return Math.max(0.0D, now - rouletteStartedAt);
        }

        private void selectRouletteClip(ClipProgram program) {
            String name = program == null ? "" : program.clip().name();
            if (!name.equals(rouletteClip)) {
                clearRouletteTimeline();
                rouletteClip = name;
                if (!name.isEmpty()) {
                    lastLocalTime.remove(name);
                }
            }
        }

        private boolean shouldStopRoulette(ClipProgram program, double elapsed) {
            if (rouletteStopSent || program.clip().playback() != AnimationClip.Playback.ONCE
                    || elapsed <= program.duration()) {
                return false;
            }
            rouletteStopSent = true;
            return true;
        }

        private void clearRouletteTimeline() {
            if (!rouletteClip.isEmpty()) {
                environment.stopSoundScope(rouletteClip);
                lastLocalTime.remove(rouletteClip);
                rouletteClip = "";
            }
        }
    }

    public static void clearSoundOutput() {
        ClientSoundOutput.clear();
        ClientParticleOutput.clear();
        ClientAttackSoundRouter.clear();
    }

    public static void releaseSoundOutput(String modelId) {
        ClientSoundOutput.stopModel(modelId);
    }
}
