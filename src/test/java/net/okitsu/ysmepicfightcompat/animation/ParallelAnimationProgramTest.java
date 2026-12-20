package net.okitsu.ysmepicfightcompat.animation;

import net.minecraft.world.InteractionHand;
import net.okitsu.ysmepicfightcompat.geometry.GeometryDocument;
import net.okitsu.ysmepicfightcompat.mesh.AuxiliaryBoneLayout;
import net.okitsu.ysmepicfightcompat.mesh.HumanoidRig;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;
import yesman.epicfight.api.utils.math.OpenMatrix4f;
import yesman.epicfight.api.utils.math.Vec4f;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ParallelAnimationProgramTest {
    @Test
    void numericTrackReuseStillReevaluatesDynamicBlendWeightAtTheSameTime() {
        GeometryDocument geometry = headAndEar();
        AnimationClip clip = new AnimationClip("parallel0");
        clip.blendWeight().setExpression("v.weight");
        AnimationClip.BoneTracks tracks = new AnimationClip.BoneTracks();
        tracks.rotation(linearTrack(1, 0, 0, 0, 0, 0, 80));
        clip.boneTracks().put("ear", tracks);
        ParallelAnimationProgram program = program(geometry, clip);
        NeutralEnvironment environment = new NeutralEnvironment();
        environment.writeVariable(ExpressionEngine.slot("v.weight"), 1);
        Matrix4f first = new Matrix4f().translation(0, 1, 0)
                .rotateZ((float) Math.toRadians(20)).translate(0, -1, 0);
        assertMatrix(first, program.sampleAt(0.25, environment).parallelDeltas()[1]);

        environment.writeVariable(ExpressionEngine.slot("v.weight"), 2);
        Matrix4f second = new Matrix4f().translation(0, 1, 0)
                .rotateZ((float) Math.toRadians(40)).translate(0, -1, 0);
        assertMatrix(second, program.sampleAt(0.25, environment).parallelDeltas()[1]);
    }

    @Test
    void warmNumericTrackDoesNotSuppressScriptBoneSideEffectsOnRepeatDraws() {
        GeometryDocument geometry = headAndEar();
        AnimationClip script = new AnimationClip("pre_parallel0");
        script.boneTracks().put("molang", rotationExpression("v.calls+=1", "0", "0"));
        AnimationClip pose = new AnimationClip("parallel0");
        AnimationClip.BoneTracks tracks = new AnimationClip.BoneTracks();
        tracks.rotation(linearTrack(1, 0, 0, 0, 0, 0, 80));
        pose.boneTracks().put("ear", tracks);
        ParallelAnimationProgram program = new ParallelAnimationProgram(geometry,
                Map.of(script.name(), script, pose.name(), pose),
                AuxiliaryBoneLayout.create(geometry), 1, 1);
        NeutralEnvironment environment = new NeutralEnvironment();

        program.sampleAt(0.25, environment);
        assertEquals(1, environment.value("v.calls"));
        program.sampleAt(0.25, environment);
        assertEquals(2, environment.value("v.calls"));
    }

    @Test
    void numericTrackReuseDoesNotRetainThePreviousPoseOwnershipOrComposition() {
        GeometryDocument geometry = headAndEar();
        AnimationClip walk = new AnimationClip("walk");
        AnimationClip.BoneTracks tracks = new AnimationClip.BoneTracks();
        tracks.rotation(linearTrack(1, 0, 0, 0, 0, 0, 80));
        walk.boneTracks().put("ear", tracks);
        ParallelAnimationProgram program = program(geometry, walk);
        NeutralEnvironment environment = new NeutralEnvironment();
        AnimationControllerProgram.RuntimeState controller = new AnimationControllerProgram.RuntimeState();

        ParallelAnimationProgram.Frame owned = program.sampleMovementAt(0.25,
                List.of(walk.name()), walk.name(), MovementAnimationType.WALK, environment, controller);
        assertTrue(owned.replaceEpicFightPose());
        assertFalse(isIdentity(owned.wholeModelDeltas()[1]));
        ParallelAnimationProgram.Frame parallel = program.sampleAutomaticAt(0.25,
                List.of(walk.name()), environment);
        assertFalse(parallel.replaceEpicFightPose());
        assertIdentity(parallel.wholeModelDeltas()[1]);
        assertFalse(isIdentity(parallel.parallelDeltas()[1]));
        ParallelAnimationProgram.Frame restored = program.sampleMovementAt(0.25,
                List.of(walk.name()), walk.name(), MovementAnimationType.WALK, environment, controller);
        assertTrue(restored.replaceEpicFightPose());
        assertFalse(isIdentity(restored.wholeModelDeltas()[1]));
        assertIdentity(restored.parallelDeltas()[1]);
    }

    @Test
    void controllerTimelinesEmitOutputsOnlyForNonZeroWeights() {
        assertFalse(ParallelAnimationProgram.emitsControllerOutputs(0.0F));
        assertFalse(ParallelAnimationProgram.emitsControllerOutputs(Float.NaN));
        assertTrue(ParallelAnimationProgram.emitsControllerOutputs(1.0F));
        assertTrue(ParallelAnimationProgram.emitsControllerOutputs(-0.5F));
    }

    @Test
    void detectsAuthoredSoundFromAllowedSwingControllerDefinitions() {
        AnimationClip attack = new AnimationClip("sword_idle_attack1");
        attack.soundEffects().add(new AnimationClip.SoundEvent(0.0417F, "atk1"));
        AnimationController.State state = new AnimationController.State(
                "attack", List.of(new AnimationController.AnimationReference(
                attack.name(), "ctrl.idle")), List.of(), List.of(), List.of(),
                new AnimationController.BlendTransition(0.0F, List.of()), false);
        AnimationController controller = new AnimationController(
                "player.post_swing", "attack", Map.of("attack", state));

        assertTrue(ParallelAnimationProgram.authoredSwingControllerSound(
                Map.of(controller.name(), controller), Set.of(controller.name()),
                Map.of(attack.name(), attack)));
        assertFalse(ParallelAnimationProgram.authoredSwingControllerSound(
                Map.of(controller.name(), controller), Set.of(),
                Map.of(attack.name(), attack)));
    }

    @Test
    void keepsAnimationTimeMonotonicWhenPartialTickRewindsWithinTheSameTick() {
        assertEquals(5.04D, ParallelAnimationProgram.stableSampleTime(
                100, 5.0D, 100, 5.04D));
        assertEquals(1.0D, ParallelAnimationProgram.stableSampleTime(
                20, 1.0D, 100, 5.04D));
    }

    @Test
    void restartsTheRouletteTimelineForARepeatedMaidRequest() {
        OfficialRoamingVariables.RouletteState sameGeneration =
                new OfficialRoamingVariables.RouletteState("extra0", true, 4L);
        OfficialRoamingVariables.RouletteState nextGeneration =
                new OfficialRoamingVariables.RouletteState("extra0", true, 5L);

        assertFalse(ParallelAnimationProgram.rouletteTimelineChanged(
                "extra0", 4L, sameGeneration));
        assertTrue(ParallelAnimationProgram.rouletteTimelineChanged(
                "extra0", 4L, nextGeneration));
        assertTrue(ParallelAnimationProgram.rouletteTimelineChanged(
                "extra1", 5L, nextGeneration));
        assertFalse(ParallelAnimationProgram.rouletteTimelineChanged(
                "extra0", 4L,
                new OfficialRoamingVariables.RouletteState("extra0", false, 5L)));
    }

    @Test
    void leavesPlayerRouletteAudioToOfficialYsmButOwnsMaidAudio() {
        assertFalse(ParallelAnimationProgram.compatOwnsRouletteSound(true));
        assertTrue(ParallelAnimationProgram.compatOwnsRouletteSound(false));
    }

    @Test
    void distanceLodKeepsNearActorsContinuousAndBoundsFarUpdateRates() {
        assertEquals(0.0D, ParallelAnimationProgram.lodIntervalSeconds(16.0D * 16.0D));
        assertEquals(1.0D / 20.0D,
                ParallelAnimationProgram.lodIntervalSeconds(24.0D * 24.0D));
        assertEquals(2.0D / 20.0D,
                ParallelAnimationProgram.lodIntervalSeconds(48.0D * 48.0D));
        assertEquals(4.0D / 20.0D,
                ParallelAnimationProgram.lodIntervalSeconds(96.0D * 96.0D));
    }

    @Test
    void keepsParallelAndRouletteTransformsInUnifiedFullBodyHierarchy() {
        GeometryDocument geometry = headAndEar();
        AnimationClip parallel = new AnimationClip("pre_parallel0");
        parallel.boneTracks().put("ear", rotation(0.0D, 0.0D, 15.0D));
        AnimationClip roulette = new AnimationClip("extra0");
        roulette.boneTracks().put("head", rotation(0.0D, 0.0D, 90.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(parallel.name(), parallel, roulette.name(), roulette),
                AuxiliaryBoneLayout.create(geometry), 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                0.0D, "extra0", 0.0D, new NeutralEnvironment());

        Matrix4f parallelEar = new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                .rotateZ((float) Math.toRadians(15.0D)).translate(0.0F, -1.0F, 0.0F);
        Matrix4f rouletteHead = new Matrix4f()
                .rotateZ((float) Math.toRadians(90.0D));
        assertIdentity(frame.parallelDeltas()[0]);
        assertIdentity(frame.parallelDeltas()[1]);
        assertMatrix(rouletteHead, frame.wholeModelDeltas()[0]);
        assertMatrix(new Matrix4f(rouletteHead).mul(parallelEar),
                frame.wholeModelDeltas()[1]);
        assertTrue(frame.replaceEpicFightPose());
    }

    @Test
    void appliesRouletteTracksToMajorBonesAndTheirChildren() {
        GeometryDocument geometry = headAndEar();
        AnimationClip clip = new AnimationClip("extra0");
        clip.boneTracks().put("head", rotation(0.0D, 0.0D, 90.0D));
        ParallelAnimationProgram program = program(geometry, clip);

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                0.0D, "extra0", 0.0D, new NeutralEnvironment());

        Matrix4f expected = new Matrix4f().rotateZ((float) Math.toRadians(90.0D));
        assertMatrix(expected, frame.wholeModelDeltas()[0]);
        assertMatrix(expected, frame.wholeModelDeltas()[1]);
        assertIdentity(frame.parallelDeltas()[0]);
        assertIdentity(frame.parallelDeltas()[1]);
    }

    @Test
    void leavesThePoseUntouchedWhenTheSelectedRouletteClipIsUnknown() {
        GeometryDocument geometry = headAndEar();
        AnimationClip clip = new AnimationClip("extra0");
        clip.boneTracks().put("head", rotation(0.0D, 0.0D, 90.0D));
        ParallelAnimationProgram program = program(geometry, clip);

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                0.0D, "missing", 0.0D, new NeutralEnvironment());

        assertIdentity(frame.wholeModelDeltas()[0]);
        assertIdentity(frame.wholeModelDeltas()[1]);
    }

    @Test
    void releasesAOneShotRoulettePoseAfterItsDuration() {
        GeometryDocument geometry = headAndEar();
        AnimationClip clip = new AnimationClip("extra0");
        clip.duration(1.0F);
        clip.boneTracks().put("head", rotation(0.0D, 0.0D, 90.0D));
        ParallelAnimationProgram program = program(geometry, clip);

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                0.0D, "extra0", 1.1D, new NeutralEnvironment());

        assertIdentity(frame.wholeModelDeltas()[0]);
        assertIdentity(frame.wholeModelDeltas()[1]);
    }

    @Test
    void holdsTheLastRoulettePoseWhenTheClipRequestsIt() {
        GeometryDocument geometry = headAndEar();
        AnimationClip clip = new AnimationClip("extra0");
        clip.duration(1.0F);
        clip.playback(AnimationClip.Playback.HOLD_LAST_FRAME);
        clip.boneTracks().put("head", rotation(0.0D, 0.0D, 90.0D));
        ParallelAnimationProgram program = program(geometry, clip);

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                0.0D, "extra0", 1.1D, new NeutralEnvironment());

        assertFalse(isIdentity(frame.wholeModelDeltas()[0]));
        assertFalse(isIdentity(frame.wholeModelDeltas()[1]));
    }

    @Test
    void appliesNonMountedAutomaticAnimationsOnlyToAuxiliaryBones() {
        GeometryDocument geometry = headAndEar();
        AnimationClip idle = new AnimationClip("idle");
        idle.playback(AnimationClip.Playback.REPEAT);
        idle.boneTracks().put("head", rotation(0.0D, 0.0D, 90.0D));
        idle.boneTracks().put("ear", rotation(0.0D, 0.0D, 20.0D));
        ParallelAnimationProgram program = program(geometry, idle);

        ParallelAnimationProgram.Frame frame = program.sampleAutomaticAt(
                0.0D, List.of("idle"), new NeutralEnvironment());

        assertIdentity(frame.parallelDeltas()[0]);
        Matrix4f animated = new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                .rotateZ((float) Math.toRadians(20.0D)).translate(0.0F, -1.0F, 0.0F);
        assertMatrix(animated, frame.parallelDeltas()[1]);
        assertFalse(frame.replaceEpicFightPose());
    }

    @Test
    void ignoresAutomaticTransformsOnWrappersAboveEpicFightBones() {
        GeometryDocument geometry = wrappedRootAndTail();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip fly = new AnimationClip("fly");
        fly.playback(AnimationClip.Playback.REPEAT);
        fly.boneTracks().put("MRoot", rotation(0.0D, 0.0D, 90.0D));
        fly.boneTracks().put("tail", rotation(0.0D, 0.0D, 20.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(fly.name(), fly), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleAutomaticAt(
                0.0D, List.of("fly"), new NeutralEnvironment());

        assertIdentity(frame.parallelDeltas()[layout.entryForBoneName("MRoot").auxiliaryIndex()]);
        assertIdentity(frame.parallelDeltas()[layout.entryForBoneName("Root").auxiliaryIndex()]);
        assertIdentity(frame.parallelDeltas()[layout.entryForBoneName("MHead").auxiliaryIndex()]);
        assertIdentity(frame.parallelDeltas()[layout.entryForBoneName("Head").auxiliaryIndex()]);
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(20.0D)),
                frame.parallelDeltas()[layout.entryForBoneName("tail").auxiliaryIndex()]);
        assertFalse(frame.replaceEpicFightPose());
    }

    @Test
    void configuredMovementOwnsTheWholeHierarchyAndOnlyPromotesMainControllers() {
        GeometryDocument geometry = wrappedRootAndTail();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip run = new AnimationClip("run");
        run.playback(AnimationClip.Playback.REPEAT);
        run.boneTracks().put("MRoot", rotation(0.0D, 12.0D, 0.0D));
        run.boneTracks().put("Root", rotation(8.0D, 0.0D, 0.0D));
        run.boneTracks().put("tail", rotation(0.0D, 0.0D, 20.0D));
        AnimationClip postMain = new AnimationClip("movement_post_main");
        postMain.boneTracks().put("Head", rotation(15.0D, 0.0D, 0.0D));
        AnimationClip statePose = new AnimationClip("movement_state_pose");
        statePose.boneTracks().put("Head", rotation(75.0D, 0.0D, 0.0D));
        AnimationController mainController = constantController(
                "player.post_main", postMain);
        AnimationController stateController = constantController(
                "player.state", statePose);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(run.name(), run, postMain.name(), postMain,
                statePose.name(), statePose),
                Map.of(mainController.name(), mainController,
                        stateController.name(), stateController),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.0D, List.of(run.name()), run.name(), MovementAnimationType.RUN,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertTrue(frame.replaceEpicFightPose());
        assertEquals("run:run", frame.movementPoseKey());
        assertFalse(isIdentity(frame.wholeModelDeltas()[
                layout.entryForBoneName("MRoot").auxiliaryIndex()]));
        assertFalse(isIdentity(frame.wholeModelDeltas()[
                layout.entryForBoneName("Root").auxiliaryIndex()]));
        assertFalse(isIdentity(frame.wholeModelDeltas()[
                layout.entryForBoneName("Head").auxiliaryIndex()]));
        assertFalse(isIdentity(frame.wholeModelDeltas()[
                layout.entryForBoneName("tail").auxiliaryIndex()]));

        ParallelAnimationProgram onlyState = new ParallelAnimationProgram(
                geometry, Map.of(run.name(), run, statePose.name(), statePose),
                Map.of(stateController.name(), stateController),
                layout, 1.0F, 1.0F);
        ParallelAnimationProgram.Frame withoutPromotedState = onlyState.sampleMovementAt(
                0.0D, List.of(run.name()), run.name(), MovementAnimationType.RUN,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        ParallelAnimationProgram onlyRun = new ParallelAnimationProgram(
                geometry, Map.of(run.name(), run), Map.of(),
                layout, 1.0F, 1.0F);
        ParallelAnimationProgram.Frame runBaseline = onlyRun.sampleMovementAt(
                0.0D, List.of(run.name()), run.name(), MovementAnimationType.RUN,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        int head = layout.entryForBoneName("Head").auxiliaryIndex();
        assertMatrixEquals(runBaseline.wholeModelDeltas()[head],
                withoutPromotedState.wholeModelDeltas()[head]);
    }

    @Test
    void configuredOnceMovementCyclesWhileTheStateRemainsSelected() {
        GeometryDocument geometry = headAndEar();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip run = new AnimationClip("run");
        run.duration(1.0F);
        run.boneTracks().put("ear", rotation(0.0D, 0.0D, 35.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(run.name(), run), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                2.25D, List.of(run.name()), run.name(), MovementAnimationType.RUN,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        int ear = layout.entryForBoneName("ear").auxiliaryIndex();
        assertTrue(frame.replaceEpicFightPose());
        assertEquals("run:run", frame.movementPoseKey());
        assertFalse(isIdentity(frame.wholeModelDeltas()[ear]));
    }

    @Test
    void configuredMovementLetsMainUndoPreParallelVisibilityScale() {
        GeometryDocument geometry = headAndEar();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip pre = new AnimationClip("pre_parallel1");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("ear", hidden);
        AnimationClip fly = new AnimationClip("fly");
        fly.playback(AnimationClip.Playback.REPEAT);
        AnimationClip.BoneTracks visible = rotation(0.0D, 0.0D, 35.0D);
        visible.scale(constantTrack(1.0D, 1.0D, 1.0D));
        fly.boneTracks().put("ear", visible);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, fly.name(), fly),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.25D, List.of(fly.name()), fly.name(),
                MovementAnimationType.CREATIVE_FLIGHT,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        int ear = layout.entryForBoneName("ear").auxiliaryIndex();
        Matrix4f expected = new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                .rotateZ((float) Math.toRadians(35.0D))
                .translate(0.0F, -1.0F, 0.0F);
        assertTrue(frame.replaceEpicFightPose());
        assertFalse(frame.hiddenBones().contains("ear"));
        assertIdentity(frame.parallelDeltas()[ear]);
        assertMatrix(expected, frame.wholeModelDeltas()[ear]);
    }

    @Test
    void configuredSneakKeepsHeadEquipmentVisibilityInTheWholeModelHierarchy() {
        GeometryDocument geometry = equipmentMaskGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip pre = new AnimationClip("pre_parallel1");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("Mask", hidden);
        AnimationClip moving = new AnimationClip("sneak");
        moving.boneTracks().put("RightLeg", rotation(20.0D, 0.0D, 0.0D));
        AnimationClip stationary = new AnimationClip("sneaking");
        stationary.boneTracks().put("RightLeg", rotation(30.0D, 0.0D, 0.0D));
        AnimationClip equipment = new AnimationClip("head:default");
        AnimationClip.BoneTracks visible = new AnimationClip.BoneTracks();
        visible.scale(constantTrack(1.0D, 1.0D, 1.0D));
        equipment.boneTracks().put("Mask", visible);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, moving.name(), moving,
                stationary.name(), stationary, equipment.name(), equipment),
                layout, 1.0F, 1.0F);
        int mask = layout.entryForBoneName("Mask").auxiliaryIndex();

        Map.of(MovementAnimationType.SNEAK_MOVE, moving.name(),
                MovementAnimationType.SNEAK_IDLE, stationary.name()).forEach(
                (movement, main) -> {
                    ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                            0.0D, List.of(main, equipment.name()), main, movement,
                            new NeutralEnvironment(),
                            new AnimationControllerProgram.RuntimeState());

                    assertTrue(frame.replaceEpicFightPose(), movement.name());
                    assertFalse(frame.hiddenBones().contains("Mask"), movement.name());
                    assertIdentity(frame.parallelDeltas()[mask]);
                    assertIdentity(frame.wholeModelDeltas()[mask]);
                });
    }

    @Test
    void itemSwitchKeepsHeadEquipmentVisibilityInTheWholeModelHierarchy() {
        GeometryDocument geometry = equipmentMaskGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip pre = new AnimationClip("pre_parallel1");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("Mask", hidden);
        AnimationClip idle = new AnimationClip("idle");
        idle.boneTracks().put("RightLeg", rotation(10.0D, 0.0D, 0.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        hold.boneTracks().put("RightLeg", rotation(15.0D, 0.0D, 0.0D));
        AnimationClip equipment = new AnimationClip("head:default");
        AnimationClip.BoneTracks visible = new AnimationClip.BoneTracks();
        visible.scale(constantTrack(1.0D, 1.0D, 1.0D));
        equipment.boneTracks().put("Mask", visible);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, idle.name(), idle,
                hold.name(), hold, equipment.name(), equipment),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleItemSwitchAt(
                0.0D, List.of(idle.name(), hold.name(), equipment.name()),
                idle.name(), null, Set.of(InteractionHand.MAIN_HAND),
                Set.of(InteractionHand.MAIN_HAND), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        int mask = layout.entryForBoneName("Mask").auxiliaryIndex();

        assertTrue(frame.replaceEpicFightPose());
        assertFalse(frame.hiddenBones().contains("Mask"));
        assertIdentity(frame.parallelDeltas()[mask]);
        assertIdentity(frame.wholeModelDeltas()[mask]);
    }

    @Test
    void ignoresParallelTransformsOnWrappersAboveEpicFightBones() {
        GeometryDocument geometry = wrappedRootAndTail();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip parallel = new AnimationClip("parallel0");
        parallel.boneTracks().put("MRoot", rotation(0.0D, 0.0D, 90.0D));
        parallel.boneTracks().put("tail", rotation(0.0D, 0.0D, 20.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(parallel.name(), parallel), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                0.0D, new NeutralEnvironment());

        assertIdentity(frame.parallelDeltas()[layout.entryForBoneName("MRoot").auxiliaryIndex()]);
        assertIdentity(frame.parallelDeltas()[layout.entryForBoneName("Root").auxiliaryIndex()]);
        assertIdentity(frame.parallelDeltas()[layout.entryForBoneName("MHead").auxiliaryIndex()]);
        assertIdentity(frame.parallelDeltas()[layout.entryForBoneName("Head").auxiliaryIndex()]);
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(20.0D)),
                frame.parallelDeltas()[layout.entryForBoneName("tail").auxiliaryIndex()]);
    }

    @Test
    void keepsWrapperTransformsForWholeModelRouletteAnimations() {
        GeometryDocument geometry = wrappedRootAndTail();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip roulette = new AnimationClip("extra0");
        roulette.boneTracks().put("MRoot", rotation(0.0D, 0.0D, 90.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(roulette.name(), roulette), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                0.0D, "extra0", 0.0D, new NeutralEnvironment());

        Matrix4f expected = new Matrix4f().rotateZ((float) Math.toRadians(90.0D));
        assertMatrix(expected,
                frame.wholeModelDeltas()[layout.entryForBoneName("MRoot").auxiliaryIndex()]);
        assertMatrix(expected,
                frame.wholeModelDeltas()[layout.entryForBoneName("Root").auxiliaryIndex()]);
        assertMatrix(expected,
                frame.wholeModelDeltas()[layout.entryForBoneName("MHead").auxiliaryIndex()]);
        assertMatrix(expected,
                frame.wholeModelDeltas()[layout.entryForBoneName("Head").auxiliaryIndex()]);
    }

    @Test
    void appliesControllerAnimationsOnlyToAuxiliaryBones() {
        GeometryDocument geometry = headAndEar();
        AnimationClip controlled = new AnimationClip("custom.pose");
        controlled.playback(AnimationClip.Playback.REPEAT);
        controlled.boneTracks().put("head", rotation(0.0D, 0.0D, 90.0D));
        controlled.boneTracks().put("ear", rotation(0.0D, 0.0D, 20.0D));
        AnimationController.State state = new AnimationController.State(
                "default", List.of(new AnimationController.AnimationReference(
                controlled.name(), "1")), List.of(), List.of(), List.of(),
                new AnimationController.BlendTransition(0.0F, List.of()), false);
        AnimationController controller = new AnimationController(
                "player.parallel_4", "default", Map.of("default", state));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(controlled.name(), controlled),
                Map.of(controller.name(), controller), AuxiliaryBoneLayout.create(geometry),
                1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleControllersAt(
                0.0D, new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertIdentity(frame.parallelDeltas()[0]);
        Matrix4f animated = new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                .rotateZ((float) Math.toRadians(20.0D)).translate(0.0F, -1.0F, 0.0F);
        assertMatrix(animated, frame.parallelDeltas()[1]);
        assertFalse(frame.replaceEpicFightPose());
    }

    @Test
    void appliesMountedStatesToMajorBonesAndTheirChildrenInWholeModelSpace() {
        GeometryDocument geometry = headAndEar();
        AnimationClip boat = new AnimationClip("boat");
        boat.playback(AnimationClip.Playback.REPEAT);
        boat.boneTracks().put("head", rotation(0.0D, 0.0D, 90.0D));
        ParallelAnimationProgram program = program(geometry, boat);

        ParallelAnimationProgram.Frame frame = program.sampleAutomaticAt(
                0.0D, List.of("boat"), new NeutralEnvironment());

        Matrix4f expected = new Matrix4f().rotateZ((float) Math.toRadians(90.0D));
        assertMatrix(expected, frame.wholeModelDeltas()[0]);
        assertMatrix(expected, frame.wholeModelDeltas()[1]);
        assertIdentity(frame.parallelDeltas()[0]);
        assertIdentity(frame.parallelDeltas()[1]);
        assertTrue(frame.replaceEpicFightPose());
    }

    @Test
    void recognizesEveryMountedStateAndVehicleConditionAsWholeModelAnimation() {
        assertTrue(ParallelAnimationProgram.isWholeModelMountedClip("boat"));
        assertTrue(ParallelAnimationProgram.isWholeModelMountedClip("ride_pig"));
        assertTrue(ParallelAnimationProgram.isWholeModelMountedClip("ride"));
        assertTrue(ParallelAnimationProgram.isWholeModelMountedClip("sit"));
        assertTrue(ParallelAnimationProgram.isWholeModelMountedClip(
                "vehicle$minecraft:boat"));
        assertTrue(ParallelAnimationProgram.isWholeModelMountedClip(
                "vehicle#minecraft:boats"));
        assertFalse(ParallelAnimationProgram.isWholeModelMountedClip("passenger:minecraft:pig"));
        assertFalse(ParallelAnimationProgram.isWholeModelMountedClip("idle"));
    }

    @Test
    void composesAutomaticPriorityBetweenPreParallelAndParallel() {
        GeometryDocument geometry = headAndEar();
        AnimationClip pre = new AnimationClip("pre_parallel0");
        pre.boneTracks().put("ear", rotation(0.0D, 0.0D, 10.0D));
        AnimationClip idle = new AnimationClip("idle");
        idle.boneTracks().put("ear", rotation(0.0D, 0.0D, 20.0D));
        AnimationClip equipment = new AnimationClip("head:default");
        equipment.boneTracks().put("ear", rotation(0.0D, 0.0D, 30.0D));
        AnimationClip parallel = new AnimationClip("parallel0");
        parallel.boneTracks().put("ear", rotation(0.0D, 0.0D, 5.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, idle.name(), idle,
                equipment.name(), equipment, parallel.name(), parallel),
                AuxiliaryBoneLayout.create(geometry), 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleAutomaticAt(
                0.0D, List.of("idle", "head:default"),
                new NeutralEnvironment());

        Matrix4f animated = new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                .rotateZ((float) Math.toRadians(35.0D)).translate(0.0F, -1.0F, 0.0F);
        assertMatrix(animated, frame.parallelDeltas()[1]);
    }

    @Test
    void keepsHandItemAuxiliaryBonesForAutomaticButNotRoulettePlayback() {
        GeometryDocument geometry = headAndEar();
        AnimationClip condition = new AnimationClip("hold_mainhand:sword");
        condition.boneTracks().put("ear", rotation(0.0D, 0.0D, 90.0D));
        ParallelAnimationProgram program = program(geometry, condition);

        assertFalse(program.isEmpty());

        ParallelAnimationProgram.Frame automatic = program.sampleAutomaticAt(
                0.0D, List.of(condition.name()), new NeutralEnvironment());
        assertIdentity(automatic.parallelDeltas()[0]);
        Matrix4f expectedEar = new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                .rotateZ((float) Math.toRadians(90.0D))
                .translate(0.0F, -1.0F, 0.0F);
        assertMatrix(expectedEar, automatic.parallelDeltas()[1]);

        ParallelAnimationProgram.Frame roulette = program.sampleAt(
                0.0D, condition.name(), 0.0D, new NeutralEnvironment());
        assertIdentity(roulette.wholeModelDeltas()[0]);
        assertIdentity(roulette.wholeModelDeltas()[1]);
    }

    @Test
    void customBowReleaseUsesOfficialThreeTickEndingTransition() {
        assertEquals(1.0F, ParallelAnimationProgram.fullBodyEndingWeight(0.0D),
                0.00001F);
        assertEquals(2.0F / 3.0F,
                ParallelAnimationProgram.fullBodyEndingWeight(0.05D), 0.00001F);
        assertEquals(1.0F / 3.0F,
                ParallelAnimationProgram.fullBodyEndingWeight(0.10D), 0.00001F);
        assertEquals(0.0F,
                ParallelAnimationProgram.fullBodyEndingWeight(0.15D), 0.00001F);
        assertEquals(0.0F,
                ParallelAnimationProgram.fullBodyEndingWeight(1.0D), 0.00001F);
    }

    @Test
    void customBowAimYawYieldsBeforeTheFinalCompositeBlend() {
        assertTrue(ParallelAnimationProgram.shouldUseCustomBowHeadYaw(
                true, false, false));
        assertTrue(ParallelAnimationProgram.shouldUseCustomBowHeadYaw(
                true, true, true));
        assertTrue(ParallelAnimationProgram.shouldUseCustomBowHeadYaw(
                false, true, false));
        assertFalse(ParallelAnimationProgram.shouldUseCustomBowHeadYaw(
                false, true, true));
        assertFalse(ParallelAnimationProgram.shouldUseCustomBowHeadYaw(
                false, false, false));
    }

    @Test
    void customBowEndingStartsEvenWhenUseAndSwingHaveAnEmptyRenderFrame() {
        assertTrue(ParallelAnimationProgram.shouldStartFullBodyEnding(
                AnimationConditionMatcher.ItemAction.USE, InteractionHand.MAIN_HAND,
                null, null));
        assertTrue(ParallelAnimationProgram.shouldStartFullBodyEnding(
                AnimationConditionMatcher.ItemAction.USE, InteractionHand.MAIN_HAND,
                AnimationConditionMatcher.ItemAction.SWING,
                InteractionHand.MAIN_HAND));
        assertFalse(ParallelAnimationProgram.shouldStartFullBodyEnding(
                AnimationConditionMatcher.ItemAction.USE, InteractionHand.MAIN_HAND,
                AnimationConditionMatcher.ItemAction.SWING,
                InteractionHand.OFF_HAND));
        assertFalse(ParallelAnimationProgram.shouldStartFullBodyEnding(
                AnimationConditionMatcher.ItemAction.SWING, InteractionHand.MAIN_HAND,
                AnimationConditionMatcher.ItemAction.SWING,
                InteractionHand.MAIN_HAND));
        assertTrue(ParallelAnimationProgram.shouldStartFullBodyEnding(
                AnimationConditionMatcher.ItemAction.SWING, InteractionHand.MAIN_HAND,
                null, null));
    }

    @Test
    void retainsCustomBowSwingForItsAuthoredDurationAfterEpicLayerEnds() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_bow", hidden);
        AnimationClip hold = customBowHold();
        AnimationClip release = new AnimationClip("swing:bow");
        release.duration(1.0F);
        release.playback(AnimationClip.Playback.ONCE);
        release.boneTracks().put("RightArm", rotation(0.0D, -20.0D, 0.0D));
        release.boneTracks().put("custom_bow", rotation(0.0D, -15.0D, 0.0D));
        release.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, hold.name(), hold,
                release.name(), release),
                AuxiliaryBoneLayout.create(geometry), 1.0F, 1.0F);
        ParallelAnimationProgram.FullBodySwingState state =
                new ParallelAnimationProgram.FullBodySwingState();
        AutomaticAnimationSelector.ActiveClip raw =
                new AutomaticAnimationSelector.ActiveClip(release.name(), 0.0D, true);

        List<AutomaticAnimationSelector.ActiveClip> started =
                program.updateFullBodySwingPlayback(List.of(raw), 10.0D, state);
        assertEquals(1, started.size());
        assertEquals(0.0D, started.get(0).elapsed(), 0.00001D);
        assertTrue(started.get(0).restarted());
        assertEquals(Set.of(InteractionHand.MAIN_HAND),
                program.customFullBodyInputHands(List.of(raw)));

        List<AutomaticAnimationSelector.ActiveClip> retained =
                program.updateFullBodySwingPlayback(List.of(), 10.6D, state);
        assertEquals(1, retained.size());
        assertEquals(release.name(), retained.get(0).name());
        assertEquals(0.6D, retained.get(0).elapsed(), 0.00001D);
        assertFalse(retained.get(0).restarted());
        assertEquals(Set.of(), program.customFullBodyInputHands(List.of()));

        List<AutomaticAnimationSelector.ActiveClip> finalFrame =
                program.updateFullBodySwingPlayback(List.of(), 11.0D, state);
        assertEquals(1, finalFrame.size());
        assertEquals(1.0D, finalFrame.get(0).elapsed(), 0.00001D);
        assertTrue(program.updateFullBodySwingPlayback(
                List.of(), 11.01D, state).isEmpty());

        state.reset();
        program.updateFullBodySwingPlayback(List.of(raw), 20.0D, state);
        List<AutomaticAnimationSelector.ActiveClip> skippedEndpoint =
                program.updateFullBodySwingPlayback(List.of(), 21.2D, state);
        assertEquals(1, skippedEndpoint.size());
        assertEquals(1.0D, skippedEndpoint.get(0).elapsed(), 0.00001D,
                "a skipped render sample must still publish the authored endpoint once");
        assertTrue(program.updateFullBodySwingPlayback(
                List.of(), 21.21D, state).isEmpty());
    }

    @Test
    void restartedSwingRestartsRetainedCustomBowAction() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_bow", hidden);
        AnimationClip hold = customBowHold();
        AnimationClip release = new AnimationClip("swing:bow");
        release.duration(1.0F);
        release.boneTracks().put("custom_bow", rotation(0.0D, -15.0D, 0.0D));
        release.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, hold.name(), hold,
                release.name(), release),
                AuxiliaryBoneLayout.create(geometry), 1.0F, 1.0F);
        ParallelAnimationProgram.FullBodySwingState state =
                new ParallelAnimationProgram.FullBodySwingState();
        program.updateFullBodySwingPlayback(List.of(
                new AutomaticAnimationSelector.ActiveClip(
                        release.name(), 0.0D, true)), 4.0D, state);

        List<AutomaticAnimationSelector.ActiveClip> restarted =
                program.updateFullBodySwingPlayback(List.of(
                        new AutomaticAnimationSelector.ActiveClip(
                                release.name(), 0.0D, true)), 4.8D, state);
        assertEquals(0.0D, restarted.get(0).elapsed(), 0.00001D);
        List<AutomaticAnimationSelector.ActiveClip> retained =
                program.updateFullBodySwingPlayback(List.of(), 5.7D, state);
        assertEquals(0.9D, retained.get(0).elapsed(), 0.00001D);
    }

    @Test
    void longRawSwingDoesNotRestartACompletedAuthoredBowAction() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_bow", hidden);
        AnimationClip hold = customBowHold();
        AnimationClip release = new AnimationClip("swing:bow");
        release.duration(0.5F);
        release.boneTracks().put("custom_bow", rotation(0.0D, -15.0D, 0.0D));
        release.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, hold.name(), hold,
                release.name(), release),
                AuxiliaryBoneLayout.create(geometry), 1.0F, 1.0F);
        ParallelAnimationProgram.FullBodySwingState state =
                new ParallelAnimationProgram.FullBodySwingState();
        program.updateFullBodySwingPlayback(List.of(
                new AutomaticAnimationSelector.ActiveClip(
                        release.name(), 0.0D, true)), 2.0D, state);

        List<AutomaticAnimationSelector.ActiveClip> endpoint =
                program.updateFullBodySwingPlayback(List.of(
                        new AutomaticAnimationSelector.ActiveClip(
                                release.name(), 0.6D, false)), 2.6D, state);
        assertEquals(1, endpoint.size());
        assertEquals(0.5D, endpoint.get(0).elapsed(), 0.00001D);
        assertTrue(program.updateFullBodySwingPlayback(List.of(
                new AutomaticAnimationSelector.ActiveClip(
                        release.name(), 0.7D, false)), 2.7D, state).isEmpty());

        List<AutomaticAnimationSelector.ActiveClip> restarted =
                program.updateFullBodySwingPlayback(List.of(
                        new AutomaticAnimationSelector.ActiveClip(
                                release.name(), 0.0D, true)), 2.8D, state);
        assertEquals(1, restarted.size());
        assertEquals(0.0D, restarted.get(0).elapsed(), 0.00001D);
        assertTrue(restarted.get(0).restarted());
    }

    @Test
    void keepsHoldVisibilityUnderTheCurrentSwingOverlay() {
        GeometryDocument geometry = heldAndBackProps();
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("held_staff", hidden);
        AnimationClip.BoneTracks visible = new AnimationClip.BoneTracks();
        visible.scale(constantTrack(1.0D, 1.0D, 1.0D));
        AnimationClip.BoneTracks hiddenBack = new AnimationClip.BoneTracks();
        hiddenBack.scale(constantTrack(0.0D, 0.0D, 0.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        hold.boneTracks().put("held_staff", visible);
        hold.boneTracks().put("back_staff", hiddenBack);
        AnimationClip swing = new AnimationClip("swing:sword");
        swing.boneTracks().put("held_staff", rotation(0.0D, 0.0D, 35.0D));
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, hold.name(), hold,
                swing.name(), swing), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame idle = program.sampleAt(
                0.0D, new NeutralEnvironment());
        assertTrue(idle.hiddenBones().contains("held_staff"));
        assertFalse(idle.hiddenBones().contains("back_staff"));

        ParallelAnimationProgram.Frame attacking = program.sampleAutomaticAt(
                0.0D, List.of(hold.name(), swing.name()), new NeutralEnvironment());
        assertFalse(attacking.hiddenBones().contains("held_staff"));
        assertTrue(attacking.hiddenBones().contains("back_staff"));
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(35.0D)),
                attacking.parallelDeltas()[
                        layout.entryForBoneName("held_staff").auxiliaryIndex()]);
    }

    @Test
    void stripsAuthoredArmMotionBeforeAttachingACustomPropToTheToolJoint() {
        GeometryDocument geometry = handPropGeometry();
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_prop", hidden);

        AnimationClip firstHold = customSwordHold(15.0D);
        AnimationClip secondHold = customSwordHold(115.0D);
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        ParallelAnimationProgram first = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, firstHold.name(), firstHold),
                layout, 1.0F, 1.0F);
        ParallelAnimationProgram second = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, secondHold.name(), secondHold),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame firstFrame = first.sampleAutomaticAt(
                0.0D, List.of(firstHold.name()), new NeutralEnvironment());
        ParallelAnimationProgram.Frame secondFrame = second.sampleAutomaticAt(
                0.0D, List.of(secondHold.name()), new NeutralEnvironment());
        int prop = layout.entryForBoneName("custom_prop").auxiliaryIndex();

        assertEquals(HumanoidRig.RIGHT_TOOL,
                firstFrame.heldItemAnchorJoints()[prop]);
        assertMatrixEquals(firstFrame.heldItemDeltas()[prop],
                secondFrame.heldItemDeltas()[prop]);
        assertMatrix(new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                        .rotateZ((float) Math.toRadians(35.0D))
                        .translate(0.0F, -1.0F, 0.0F),
                firstFrame.heldItemDeltas()[prop]);
    }

    @Test
    void ordinaryParallelControllerKeepsAnActiveHeldPropInItsAttachmentPose() {
        GeometryDocument geometry = handPropGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_prop", hidden);
        AnimationClip hold = customSwordHold(15.0D);
        AnimationClip parallelPose = new AnimationClip("custom.pose");
        parallelPose.boneTracks().put("custom_prop", rotation(0.0D, 0.0D, 75.0D));
        int prop = layout.entryForBoneName("custom_prop").auxiliaryIndex();

        for (String name : List.of("player.parallel_4", "player.parallel_prop")) {
            AnimationController controller = constantController(name, parallelPose);
            ParallelAnimationProgram program = new ParallelAnimationProgram(
                    geometry, Map.of(pre.name(), pre, hold.name(), hold,
                    parallelPose.name(), parallelPose),
                    Map.of(controller.name(), controller), layout, 1.0F, 1.0F);

            ParallelAnimationProgram.Frame frame = program.sampleAutomaticAndControllersAt(
                    0.0D, List.of(hold.name()), new NeutralEnvironment(),
                    new AnimationControllerProgram.RuntimeState());

            assertFalse(frame.replaceEpicFightPose(), name);
            assertFalse(frame.customFullBodyPose(), name);
            assertTrue(frame.replaceEpicFightAnchors()[prop], name);
            assertEquals(HumanoidRig.RIGHT_TOOL, frame.heldItemAnchorJoints()[prop], name);
            assertTrue(frame.suppressParallelDeltas()[prop], name);
            assertFalse(frame.hiddenBones().contains("custom_prop"), name);
            assertMatrix(new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                            .rotateZ((float) Math.toRadians(75.0D))
                            .translate(0.0F, -1.0F, 0.0F),
                    frame.heldItemDeltas()[prop]);
            assertIdentity(frame.wholeModelDeltas()[prop]);
        }
    }

    @Test
    void movementComposesTheCompleteHeldPoseAfterItsFullBodyMain() {
        GeometryDocument geometry = handPropGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_prop", hidden);
        AnimationClip run = new AnimationClip("run");
        run.playback(AnimationClip.Playback.REPEAT);
        run.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 20.0D));
        AnimationClip firstHold = customSwordHold(15.0D);
        AnimationClip secondHold = customSwordHold(115.0D);
        CustomHeldItemPolicy firstPolicy = CustomHeldItemPolicy.create(
                geometry, Map.of(pre.name(), pre, run.name(), run,
                firstHold.name(), firstHold));
        assertEquals(AnimationConditionMatcher.ItemAction.HOLD,
                firstPolicy.clipAction(firstHold.name()));
        assertFalse(firstPolicy.replacementRoots(firstHold.name()).isEmpty());
        ParallelAnimationProgram first = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, run.name(), run,
                firstHold.name(), firstHold), layout, 1.0F, 1.0F);
        ParallelAnimationProgram second = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, run.name(), run,
                secondHold.name(), secondHold), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame movementOnlyFrame = first.sampleMovementAt(
                0.0D, List.of("run"), "run", MovementAnimationType.RUN,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        int arm = layout.entryForBoneName("RightArm").auxiliaryIndex();
        int prop = layout.entryForBoneName("custom_prop").auxiliaryIndex();
        OpenMatrix4f movementArm = new OpenMatrix4f().load(
                movementOnlyFrame.wholeModelDeltas()[arm]);
        ParallelAnimationProgram.Frame firstFrame = first.sampleMovementAt(
                0.0D, List.of("run", "hold_mainhand:sword"), "run",
                MovementAnimationType.RUN, new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        OpenMatrix4f firstArm = new OpenMatrix4f().load(
                firstFrame.wholeModelDeltas()[arm]);
        OpenMatrix4f firstProp = new OpenMatrix4f().load(
                firstFrame.wholeModelDeltas()[prop]);
        boolean firstPropHidden = firstFrame.hiddenBones().contains("custom_prop");
        ParallelAnimationProgram.Frame secondFrame = second.sampleMovementAt(
                0.0D, List.of("run", "hold_mainhand:sword"), "run",
                MovementAnimationType.RUN, new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertTrue(firstFrame.replaceEpicFightPose());
        assertFalse(firstPropHidden);
        assertFalse(matrixEquals(firstArm, movementArm),
                "the official hold arm must override the movement arm");
        assertFalse(matrixEquals(firstArm,
                        secondFrame.wholeModelDeltas()[arm]),
                "different authored hold arms must remain distinct");
        assertFalse(matrixEquals(firstProp,
                        secondFrame.wholeModelDeltas()[prop]),
                "the child prop must inherit its authored hold arm");
        assertFalse(isIdentity(firstProp));
        assertIdentity(firstFrame.heldItemDeltas()[prop]);
        assertFalse(firstFrame.replaceEpicFightAnchors()[prop]);
    }

    @Test
    void movementComposesOrdinaryHoldBodyWithoutReplacingTheEpicFightItem() {
        GeometryDocument geometry = handPropGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip crawl = new AnimationClip("climb");
        crawl.playback(AnimationClip.Playback.REPEAT);
        crawl.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 20.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        hold.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 75.0D));
        CustomHeldItemPolicy policy = CustomHeldItemPolicy.create(
                geometry, Map.of(crawl.name(), crawl, hold.name(), hold));
        assertTrue(policy.replacementRoots(hold.name()).isEmpty());
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(crawl.name(), crawl, hold.name(), hold),
                layout, 1.0F, 1.0F);
        int arm = layout.entryForBoneName("RightArm").auxiliaryIndex();

        ParallelAnimationProgram.Frame movementOnly = program.sampleMovementAt(
                0.0D, List.of(crawl.name()), crawl.name(),
                MovementAnimationType.CRAWL_MOVE, new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        OpenMatrix4f movementArm = new OpenMatrix4f().load(
                movementOnly.wholeModelDeltas()[arm]);
        ParallelAnimationProgram.Frame withHold = program.sampleMovementAt(
                0.0D, List.of(crawl.name(), hold.name()), crawl.name(),
                MovementAnimationType.CRAWL_MOVE, new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertTrue(withHold.replaceEpicFightPose());
        assertFalse(matrixEquals(
                movementArm, withHold.wholeModelDeltas()[arm]),
                "official HOLD must override the crawl arm after its movement main");
        assertIdentity(withHold.parallelDeltas()[arm]);
        for (boolean replacement : withHold.replaceEpicFightAnchors()) {
            assertFalse(replacement,
                    "ordinary HOLD body animation must retain Epic Fight item rendering");
        }
    }

    @Test
    void fastRunKeepsBothAuthoredArmsAndRestoresTheirHoldLayersAfterStowing() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip run = new AnimationClip("parcool:fast_running");
        run.boneTracks().put("LeftArm", rotation(0.0D, 0.0D, 30.0D));
        run.boneTracks().put("RightArm", rotation(0.0D, 0.0D, -35.0D));
        AnimationClip mainHold = new AnimationClip("hold_mainhand:sword");
        mainHold.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 80.0D));
        AnimationClip offHold = new AnimationClip("hold_offhand:shield");
        offHold.boneTracks().put("LeftArm", rotation(0.0D, 0.0D, 45.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(geometry,
                Map.of(run.name(), run, mainHold.name(), mainHold, offHold.name(), offHold),
                layout, 1.0F, 1.0F);
        ModAnimationSample sample = new ModAnimationSample(
                ModAnimationType.PARCOOL, run.name(), 0.0D, 1L);
        List<String> holds = List.of(mainHold.name(), offHold.name());
        int left = layout.entryForBoneName("LeftArm").auxiliaryIndex();
        int right = layout.entryForBoneName("RightArm").auxiliaryIndex();

        ParallelAnimationProgram.Frame holding = program.sampleModAnimationAt(
                0.0D, sample, holds, false, Set.of(), new NeutralEnvironment());
        assertFalse(holding.suppressHeldItemPose());
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(80.0D)),
                holding.wholeModelDeltas()[right]);

        ParallelAnimationProgram.Frame stowed = program.sampleModAnimationAt(
                0.0D, sample, holds, true, Set.of(), new NeutralEnvironment());
        assertTrue(stowed.suppressHeldItemPose());
        assertFalse(stowed.naturalLadderPose());
        assertTrue(stowed.ladderItemsInHand().isEmpty());
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(30.0D)),
                stowed.wholeModelDeltas()[left]);
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(-35.0D)),
                stowed.wholeModelDeltas()[right]);
        assertIdentity(stowed.parallelDeltas()[left]);
        assertIdentity(stowed.parallelDeltas()[right]);

        ParallelAnimationProgram.Frame restored = program.sampleModAnimationAt(
                0.0D, sample, holds, false, Set.of(), new NeutralEnvironment());
        assertFalse(restored.suppressHeldItemPose());
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(45.0D)),
                restored.wholeModelDeltas()[left]);
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(80.0D)),
                restored.wholeModelDeltas()[right]);
    }

    @Test
    void fastRunDoesNotApplyTheLadderMirrorToAnUnauthoredRightArm() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip run = new AnimationClip("parcool:fast_running");
        run.boneTracks().put("LeftArm", rotation(0.0D, 0.0D, 30.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        hold.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 80.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(geometry,
                Map.of(run.name(), run, hold.name(), hold), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame stowed = program.sampleModAnimationAt(0.0D,
                new ModAnimationSample(ModAnimationType.PARCOOL, run.name(), 0.0D, 1L),
                List.of(hold.name()), true, Set.of(), new NeutralEnvironment());

        assertTrue(stowed.suppressHeldItemPose());
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(30.0D)),
                stowed.wholeModelDeltas()[layout.entryForBoneName("LeftArm").auxiliaryIndex()]);
        assertIdentity(stowed.wholeModelDeltas()[layout.entryForBoneName("RightArm").auxiliaryIndex()]);
    }

    @Test
    void fastRunHidesCustomWeaponSubtreesAndRestoresThemWhenItemsReturn() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip run = new AnimationClip("parcool:fast_running");
        run.boneTracks().put("RightArm", rotation(0.0D, 0.0D, -35.0D));
        AnimationClip hold = customBowHold();
        ParallelAnimationProgram program = new ParallelAnimationProgram(geometry,
                Map.of(run.name(), run, hold.name(), hold), layout, 1.0F, 1.0F);
        ModAnimationSample sample = new ModAnimationSample(
                ModAnimationType.PARCOOL, run.name(), 0.0D, 1L);

        ParallelAnimationProgram.Frame stowed = program.sampleModAnimationAt(
                0.0D, sample, List.of(hold.name()), true,
                Set.of("custom_bow"), new NeutralEnvironment());
        assertTrue(stowed.hiddenBones().contains("custom_bow"));
        assertTrue(stowed.hiddenBones().contains("magic_circle"));
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(-35.0D)),
                stowed.wholeModelDeltas()[layout.entryForBoneName("RightArm").auxiliaryIndex()]);

        ParallelAnimationProgram.Frame restored = program.sampleModAnimationAt(
                0.0D, sample, List.of(hold.name()), false,
                Set.of("custom_bow"), new NeutralEnvironment());
        assertFalse(restored.hiddenBones().contains("custom_bow"));
        assertFalse(restored.hiddenBones().contains("magic_circle"));
    }

    @Test
    void ordinaryRunFallbackUsesBackStorageWithoutChangingLadderOrOtherMovementPolicies() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip run = new AnimationClip("run");
        run.boneTracks().put("RightArm", rotation(0.0D, 0.0D, -35.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        hold.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 80.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(geometry,
                Map.of(run.name(), run, hold.name(), hold), layout, 1.0F, 1.0F);
        int right = layout.entryForBoneName("RightArm").auxiliaryIndex();

        for (MovementAnimationType movement : MovementAnimationType.values()) {
            ParallelAnimationProgram.Frame frame = program.sampleMovementAt(0.0D,
                    List.of(run.name(), hold.name()), run.name(), movement,
                    false, Set.of(), Set.of(), true, new NeutralEnvironment(),
                    new AnimationControllerProgram.RuntimeState());
            assertEquals(movement == MovementAnimationType.RUN, frame.suppressHeldItemPose(), movement.name());
            assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(
                    movement == MovementAnimationType.RUN ? -35.0D : 80.0D)),
                    frame.wholeModelDeltas()[right]);
        }
        ParallelAnimationProgram.Frame ordinary = program.sampleMovementAt(0.0D,
                List.of(run.name(), hold.name()), run.name(), MovementAnimationType.RUN,
                false, Set.of(), Set.of(), false, new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        assertFalse(ordinary.suppressHeldItemPose());
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(80.0D)), ordinary.wholeModelDeltas()[right]);
        assertFalse(ParallelAnimationProgram.stowsItemsDuringYsmRun(null, null, true));
        assertFalse(ParallelAnimationProgram.stowsItemsDuringYsmRun(null, ModAnimationType.SWEM, true));
    }

    @Test
    void naturalLadderKeepsBothAuthoredArmsInsteadOfTheHeldItemPose() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip ladder = new AnimationClip("ladder_up");
        ladder.boneTracks().put("LeftArm", rotation(0.0D, 0.0D, 30.0D));
        ladder.boneTracks().put("RightArm", rotation(0.0D, 0.0D, -35.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        hold.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 80.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(ladder.name(), ladder, hold.name(), hold),
                layout, 1.0F, 1.0F);
        int left = layout.entryForBoneName("LeftArm").auxiliaryIndex();
        int right = layout.entryForBoneName("RightArm").auxiliaryIndex();

        ParallelAnimationProgram.Frame ordinary = program.sampleMovementAt(
                0.0D, List.of(ladder.name(), hold.name()), ladder.name(),
                MovementAnimationType.LADDER_UP, false,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        boolean ordinaryNaturalLadderPose = ordinary.naturalLadderPose();
        OpenMatrix4f ordinaryRightArm = new OpenMatrix4f().load(
                ordinary.wholeModelDeltas()[right]);
        ParallelAnimationProgram.Frame natural = program.sampleMovementAt(
                0.0D, List.of(ladder.name(), hold.name()), ladder.name(),
                MovementAnimationType.LADDER_UP, true,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertTrue(program.supportsNaturalLadderPose(
                ladder.name(), MovementAnimationType.LADDER_UP));
        assertFalse(ordinaryNaturalLadderPose);
        assertTrue(natural.naturalLadderPose());
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(30.0D)),
                natural.wholeModelDeltas()[left]);
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(-35.0D)),
                natural.wholeModelDeltas()[right]);
        assertFalse(matrixEquals(ordinaryRightArm,
                natural.wholeModelDeltas()[right]));
    }

    @Test
    void ordinaryBowOnANonNaturalLadderMovesTheHoldPoseToTheLeftArm() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip ladder = new AnimationClip("ladder_up");
        ladder.boneTracks().put("LeftArm", rotation(0.0D, 0.0D, 30.0D));
        ladder.boneTracks().put("RightArm", rotation(0.0D, 0.0D, -35.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:bow");
        hold.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 80.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(ladder.name(), ladder, hold.name(), hold),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.0D, List.of(ladder.name(), hold.name()), ladder.name(),
                MovementAnimationType.LADDER_UP, false,
                Set.of(InteractionHand.MAIN_HAND), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertEquals(Set.of(InteractionHand.MAIN_HAND),
                frame.ladderItemsInHand());
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(-80.0D)),
                frame.wholeModelDeltas()[
                        layout.entryForBoneName("LeftArm").auxiliaryIndex()]);
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(-35.0D)),
                frame.wholeModelDeltas()[
                        layout.entryForBoneName("RightArm").auxiliaryIndex()]);
    }

    @Test
    void ordinaryBowMirrorsAMissingRightClimbingArmWhenNaturalModeIsDisabled() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip ladder = new AnimationClip("ladder_down");
        ladder.boneTracks().put("LeftArm", rotation(0.0D, 0.0D, 30.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:bow");
        hold.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 80.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(ladder.name(), ladder, hold.name(), hold),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.0D, List.of(ladder.name(), hold.name()), ladder.name(),
                MovementAnimationType.LADDER_DOWN, false,
                Set.of(InteractionHand.MAIN_HAND), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(-80.0D)),
                frame.wholeModelDeltas()[
                        layout.entryForBoneName("LeftArm").auxiliaryIndex()]);
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(-30.0D)),
                frame.wholeModelDeltas()[
                        layout.entryForBoneName("RightArm").auxiliaryIndex()]);
    }

    @Test
    void naturalLadderMirrorsOnlyAMissingRightArmFromTheLeftControls() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip ladder = new AnimationClip("ladder_down");
        ladder.boneTracks().put("Root", rotation(0.0D, 0.0D, 12.0D));
        ladder.boneTracks().put("LeftArm", rotation(0.0D, 0.0D, 30.0D));
        ladder.boneTracks().put("LeftForeArm", rotation(0.0D, 15.0D, 20.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(ladder.name(), ladder), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame natural = program.sampleMovementAt(
                0.0D, List.of(ladder.name()), ladder.name(),
                MovementAnimationType.LADDER_DOWN, true,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(12.0D)),
                natural.wholeModelDeltas()[
                        layout.entryForBoneName("Root").auxiliaryIndex()]);
        assertMatrix(new Matrix4f()
                        .rotateZ((float) Math.toRadians(12.0D))
                        .rotateZ((float) Math.toRadians(-30.0D)),
                natural.wholeModelDeltas()[
                        layout.entryForBoneName("RightArm").auxiliaryIndex()]);
        Matrix4f expectedRightForeArm = new Matrix4f()
                        .rotateZ((float) Math.toRadians(12.0D))
                        .rotateZ((float) Math.toRadians(-30.0D))
                        .rotateZ((float) Math.toRadians(-20.0D))
                        .rotateY((float) Math.toRadians(15.0D));
        assertMatrix(expectedRightForeArm,
                natural.wholeModelDeltas()[
                        layout.entryForBoneName("RightForeArm").auxiliaryIndex()]);
        assertMatrix(expectedRightForeArm, natural.wholeModelDeltas()[
                layout.entryForBoneName("RightHandLocator").auxiliaryIndex()]);
    }

    @Test
    void naturalLadderFallsBackWhenTheMainClipAuthorsNoArmMotion() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip ladder = new AnimationClip("ladder_stillness");
        ladder.boneTracks().put("Root", rotation(0.0D, 0.0D, 12.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        hold.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 75.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(ladder.name(), ladder, hold.name(), hold),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.0D, List.of(ladder.name(), hold.name()), ladder.name(),
                MovementAnimationType.LADDER_IDLE, true,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertFalse(program.supportsNaturalLadderPose(
                ladder.name(), MovementAnimationType.LADDER_IDLE));
        assertFalse(frame.naturalLadderPose());
        assertMatrix(new Matrix4f()
                        .rotateZ((float) Math.toRadians(12.0D))
                        .rotateZ((float) Math.toRadians(75.0D)),
                frame.wholeModelDeltas()[
                        layout.entryForBoneName("RightArm").auxiliaryIndex()]);
    }

    @Test
    void naturalLadderKeepsTheEstablishedCustomWeaponPoseWithoutArmMotion() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_bow", hidden);
        AnimationClip ladder = new AnimationClip("ladder_stillness");
        ladder.boneTracks().put("Root", rotation(0.0D, 0.0D, 12.0D));
        AnimationClip hold = customBowHold();
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, ladder.name(), ladder,
                hold.name(), hold), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.0D, List.of(ladder.name(), hold.name()), ladder.name(),
                MovementAnimationType.LADDER_IDLE, true,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertFalse(frame.naturalLadderPose());
        assertFalse(frame.hiddenBones().contains("custom_bow"));
    }

    @Test
    void naturalLadderRejectsAnArmAuthoredIdleFallback() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_bow", hidden);
        AnimationClip idle = new AnimationClip("idle");
        idle.boneTracks().put("LeftArm", rotation(0.0D, 0.0D, 25.0D));
        AnimationClip hold = customBowHold();
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, idle.name(), idle,
                hold.name(), hold), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.0D, List.of(idle.name(), hold.name()), idle.name(),
                MovementAnimationType.LADDER_IDLE, true,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertFalse(program.supportsNaturalLadderPose(
                idle.name(), MovementAnimationType.LADDER_IDLE));
        assertFalse(frame.naturalLadderPose());
        assertFalse(frame.hiddenBones().contains("custom_bow"));
    }

    @Test
    void naturalLadderHidesTheCustomHeldPropWithItsOfficialPreParallelPose() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_bow", hidden);
        AnimationClip ladder = new AnimationClip("ladder_up");
        ladder.boneTracks().put("LeftArm", rotation(0.0D, 0.0D, 25.0D));
        ladder.boneTracks().put("RightArm", rotation(0.0D, 0.0D, -25.0D));
        AnimationClip hold = customBowHold();
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, ladder.name(), ladder,
                hold.name(), hold), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame natural = program.sampleMovementAt(
                0.0D, List.of(ladder.name(), hold.name()), ladder.name(),
                MovementAnimationType.LADDER_UP, true,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        boolean naturalHidesCustomProp =
                natural.hiddenBones().contains("custom_bow");
        ParallelAnimationProgram.Frame established = program.sampleMovementAt(
                0.0D, List.of(ladder.name(), hold.name()), ladder.name(),
                MovementAnimationType.LADDER_UP, false,
                new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertTrue(naturalHidesCustomProp);
        assertFalse(established.hiddenBones().contains("custom_bow"));
    }

    @Test
    void naturalLadderForcesADefaultVisibleCustomPropSubtreeHidden() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip ladder = new AnimationClip("ladder_up");
        ladder.boneTracks().put("LeftArm", rotation(0.0D, 0.0D, 25.0D));
        ladder.boneTracks().put("RightArm", rotation(0.0D, 0.0D, -25.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(ladder.name(), ladder), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame natural = program.sampleMovementAt(
                0.0D, List.of(ladder.name()), ladder.name(),
                MovementAnimationType.LADDER_UP, true, Set.of(),
                Set.of("custom_bow"), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertTrue(natural.hiddenBones().contains("custom_bow"));
        assertTrue(natural.hiddenBones().contains("magic_circle"));
    }

    @Test
    void itemSwitchComposesMainHoldAndCustomPropInOneFullBodyHierarchy() {
        GeometryDocument geometry = handPropGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_prop", hidden);
        AnimationClip idle = new AnimationClip("idle");
        idle.boneTracks().put("Root", rotation(0.0D, 0.0D, 12.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        hold.duration(1000.0F);
        AnimationClip.BoneTracks arm = new AnimationClip.BoneTracks();
        arm.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 80.0D));
        hold.boneTracks().put("RightArm", arm);
        hold.boneTracks().put("grip", rotation(0.0D, 0.0D, 0.0D));
        AnimationClip.BoneTracks prop = new AnimationClip.BoneTracks();
        prop.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 35.0D));
        prop.scale(constantTrack(1.0D, 1.0D, 1.0D));
        hold.boneTracks().put("custom_prop", prop);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, idle.name(), idle,
                hold.name(), hold), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleItemSwitchAt(
                0.25D, List.of(idle.name(), hold.name()), idle.name(), null,
                Set.of(InteractionHand.MAIN_HAND),
                Set.of(InteractionHand.MAIN_HAND), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        int root = layout.entryForBoneName("Root").auxiliaryIndex();
        int rightArm = layout.entryForBoneName("RightArm").auxiliaryIndex();
        int customProp = layout.entryForBoneName("custom_prop").auxiliaryIndex();

        assertTrue(frame.replaceEpicFightPose());
        assertFalse(isIdentity(frame.wholeModelDeltas()[root]));
        assertFalse(isIdentity(frame.wholeModelDeltas()[rightArm]));
        assertFalse(isIdentity(frame.wholeModelDeltas()[customProp]));
        assertIdentity(frame.heldItemDeltas()[customProp]);
        assertFalse(frame.replaceEpicFightAnchors()[customProp]);
        assertTrue(frame.movementPoseKey().startsWith("item-switch:"));
    }

    @Test
    void itemSwitchWithoutACustomPropAnimatesTheBodyButKeepsEpicItemRendering() {
        GeometryDocument geometry = handPropGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip idle = new AnimationClip("idle");
        idle.boneTracks().put("Root", rotation(0.0D, 0.0D, 8.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        AnimationClip.BoneTracks arm = new AnimationClip.BoneTracks();
        arm.rotation(linearTrack(0.4F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 65.0D));
        hold.boneTracks().put("RightArm", arm);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(idle.name(), idle, hold.name(), hold),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleItemSwitchAt(
                0.2D, List.of(idle.name(), hold.name()), idle.name(), null,
                Set.of(InteractionHand.MAIN_HAND),
                Set.of(InteractionHand.MAIN_HAND), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        int rightArm = layout.entryForBoneName("RightArm").auxiliaryIndex();

        assertTrue(frame.replaceEpicFightPose());
        assertFalse(isIdentity(frame.wholeModelDeltas()[rightArm]));
        for (boolean replacement : frame.replaceEpicFightAnchors()) {
            assertFalse(replacement,
                    "an ordinary Epic Fight item must not be suppressed");
        }
    }

    @Test
    void ordinaryMainhandBowSwitchExactlyMirrorsTheAuthoredOffhandPose() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip idle = new AnimationClip("idle");
        AnimationClip mainhand = new AnimationClip("hold_mainhand:bow");
        AnimationClip offhand = new AnimationClip("hold_offhand:bow");

        AnimationClip.BoneTracks mainArm = new AnimationClip.BoneTracks();
        mainArm.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 12.0D, 23.0D, 34.0D));
        mainhand.boneTracks().put("RightArm", mainArm);
        AnimationClip.BoneTracks offArm = new AnimationClip.BoneTracks();
        offArm.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 12.0D, -23.0D, -34.0D));
        offhand.boneTracks().put("LeftArm", offArm);

        AnimationClip.BoneTracks mainForearm = new AnimationClip.BoneTracks();
        mainForearm.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, -45.0D, 11.0D, 7.0D));
        mainhand.boneTracks().put("RightForeArm", mainForearm);
        AnimationClip.BoneTracks offForearm = new AnimationClip.BoneTracks();
        offForearm.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, -45.0D, -11.0D, -7.0D));
        offhand.boneTracks().put("LeftForeArm", offForearm);

        AnimationClip.BoneTracks mainLocator = new AnimationClip.BoneTracks();
        mainLocator.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 9.0D, -17.0D, 26.0D));
        mainLocator.position(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 2.0D, 3.0D, -4.0D));
        mainLocator.scale(linearTrack(0.5F,
                1.0D, 1.0D, 1.0D, 0.6D, 0.7D, 0.8D));
        mainhand.boneTracks().put("RightHandLocator", mainLocator);
        AnimationClip.BoneTracks offLocator = new AnimationClip.BoneTracks();
        offLocator.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 9.0D, 17.0D, -26.0D));
        offLocator.position(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, -2.0D, 3.0D, -4.0D));
        offLocator.scale(linearTrack(0.5F,
                1.0D, 1.0D, 1.0D, 0.6D, 0.7D, 0.8D));
        offhand.boneTracks().put("LeftHandLocator", offLocator);

        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(idle.name(), idle, mainhand.name(), mainhand,
                offhand.name(), offhand), layout, 1.0F, 1.0F);
        ParallelAnimationProgram.Frame mirrored = program.sampleItemSwitchAt(
                0.25D, List.of(idle.name(), mainhand.name()), idle.name(), null,
                Set.of(InteractionHand.MAIN_HAND),
                Set.of(InteractionHand.MAIN_HAND), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        OpenMatrix4f[] mirroredDeltas = new OpenMatrix4f[
                mirrored.wholeModelDeltas().length];
        for (int index = 0; index < mirroredDeltas.length; index++) {
            mirroredDeltas[index] = new OpenMatrix4f().load(
                    mirrored.wholeModelDeltas()[index]);
        }
        ParallelAnimationProgram.Frame authoredOffhand = program.sampleItemSwitchAt(
                0.25D, List.of(idle.name(), offhand.name()), idle.name(), null,
                Set.of(InteractionHand.OFF_HAND),
                Set.of(InteractionHand.OFF_HAND), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        for (String bone : List.of("LeftArm", "LeftForeArm", "LeftHandLocator")) {
            int index = layout.entryForBoneName(bone).auxiliaryIndex();
            assertMatrixEquals(authoredOffhand.wholeModelDeltas()[index],
                    mirroredDeltas[index]);
            assertFalse(isIdentity(mirroredDeltas[index]), bone);
        }
        for (String bone : List.of("RightArm", "RightForeArm", "RightHandLocator")) {
            assertIdentity(mirroredDeltas[
                    layout.entryForBoneName(bone).auxiliaryIndex()]);
        }
        assertEquals(Set.of(InteractionHand.MAIN_HAND), mirrored.itemSwitchHands());
    }

    @Test
    void customMainhandBowSwitchKeepsItsAuthoredRightHandPose() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip idle = new AnimationClip("idle");
        AnimationClip hold = new AnimationClip("hold_mainhand:bow");
        hold.boneTracks().put("RightArm", rotation(12.0D, 23.0D, 34.0D));
        AnimationClip.BoneTracks prop = rotation(4.0D, 5.0D, 6.0D);
        prop.scale(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 1.0D, 1.0D, 1.0D));
        hold.boneTracks().put("custom_bow", prop);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(idle.name(), idle, hold.name(), hold),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleItemSwitchAt(
                0.25D, List.of(idle.name(), hold.name()), idle.name(), null,
                Set.of(InteractionHand.MAIN_HAND),
                Set.of(InteractionHand.MAIN_HAND), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());

        assertFalse(isIdentity(frame.wholeModelDeltas()[
                layout.entryForBoneName("RightArm").auxiliaryIndex()]));
        assertIdentity(frame.wholeModelDeltas()[
                layout.entryForBoneName("LeftArm").auxiliaryIndex()]);
        assertFalse(frame.hiddenBones().contains("custom_bow"));
    }

    @Test
    void itemSwitchKeepsAnUnconfiguredMovementMainCyclingAsItsBodyBase() {
        GeometryDocument geometry = handPropGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip run = new AnimationClip("run");
        run.duration(1.0F);
        run.playback(AnimationClip.Playback.ONCE);
        AnimationClip.BoneTracks root = new AnimationClip.BoneTracks();
        root.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 40.0D));
        run.boneTracks().put("Root", root);
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        AnimationClip.BoneTracks arm = new AnimationClip.BoneTracks();
        arm.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 50.0D));
        hold.boneTracks().put("RightArm", arm);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(run.name(), run, hold.name(), hold),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleItemSwitchAt(
                1.25D, List.of(run.name(), hold.name()), run.name(),
                MovementAnimationType.RUN,
                Set.of(InteractionHand.MAIN_HAND),
                Set.of(InteractionHand.MAIN_HAND), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        int rootIndex = layout.entryForBoneName("Root").auxiliaryIndex();

        assertTrue(frame.replaceEpicFightPose());
        assertFalse(isIdentity(frame.wholeModelDeltas()[rootIndex]),
                "the selected movement main must loop even if its Bedrock flag is ONCE");
        assertTrue(frame.movementPoseKey().contains("run"));
    }

    @Test
    void itemSwitchComposesEveryRequestedLocomotionBodyBase() {
        GeometryDocument geometry = handPropGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        AnimationClip.BoneTracks holdArm = new AnimationClip.BoneTracks();
        holdArm.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 50.0D));
        hold.boneTracks().put("RightArm", holdArm);
        Map<MovementAnimationType, String> movements = Map.of(
                MovementAnimationType.WALK, "walk",
                MovementAnimationType.RUN, "run",
                MovementAnimationType.CREATIVE_FLIGHT, "fly",
                MovementAnimationType.ELYTRA_FLIGHT, "elytra_fly");
        Map<String, AnimationClip> clips = new HashMap<>();
        clips.put(hold.name(), hold);
        movements.values().forEach(name -> {
            AnimationClip clip = new AnimationClip(name);
            clip.duration(1.0F);
            clip.playback(AnimationClip.Playback.ONCE);
            AnimationClip.BoneTracks root = new AnimationClip.BoneTracks();
            root.rotation(linearTrack(0.5F,
                    0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 35.0D));
            clip.boneTracks().put("Root", root);
            clips.put(name, clip);
        });
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, clips, layout, 1.0F, 1.0F);
        int root = layout.entryForBoneName("Root").auxiliaryIndex();
        int rightArm = layout.entryForBoneName("RightArm").auxiliaryIndex();

        movements.forEach((movement, mainName) -> {
            ParallelAnimationProgram.Frame frame = program.sampleItemSwitchAt(
                    1.25D, List.of(mainName, hold.name()), mainName, movement,
                    Set.of(InteractionHand.MAIN_HAND),
                    Set.of(InteractionHand.MAIN_HAND), new NeutralEnvironment(),
                    new AnimationControllerProgram.RuntimeState());
            assertTrue(frame.replaceEpicFightPose(), movement.name());
            assertFalse(isIdentity(frame.wholeModelDeltas()[root]), movement.name());
            assertFalse(isIdentity(frame.wholeModelDeltas()[rightArm]), movement.name());
            assertTrue(frame.movementPoseKey().contains(movement.configKey()),
                    movement.name());
        });
    }

    @Test
    void configuredCrawlSwimAndLadderMainsOwnTheWholePose() {
        GeometryDocument geometry = handPropGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        Map<MovementAnimationType, String> movements = Map.ofEntries(
                Map.entry(MovementAnimationType.SWIM, "swim"),
                Map.entry(MovementAnimationType.WATER_IDLE, "swim_stand"),
                Map.entry(MovementAnimationType.CRAWL_IDLE, "climbing"),
                Map.entry(MovementAnimationType.CRAWL_MOVE, "climb"),
                Map.entry(MovementAnimationType.LADDER_IDLE, "ladder_stillness"),
                Map.entry(MovementAnimationType.LADDER_UP, "ladder_up"),
                Map.entry(MovementAnimationType.LADDER_DOWN, "ladder_down"));
        Map<String, AnimationClip> clips = new HashMap<>();
        movements.values().forEach(name -> {
            AnimationClip clip = new AnimationClip(name);
            clip.duration(1.0F);
            clip.playback(AnimationClip.Playback.REPEAT);
            clip.boneTracks().put("Root", rotation(0.0D, 0.0D, 35.0D));
            clips.put(name, clip);
        });
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, clips, layout, 1.0F, 1.0F);
        int root = layout.entryForBoneName("Root").auxiliaryIndex();

        movements.forEach((movement, mainName) -> {
            ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                    0.25D, List.of(mainName), mainName, movement,
                    new NeutralEnvironment(),
                    new AnimationControllerProgram.RuntimeState());

            assertTrue(frame.replaceEpicFightPose(), movement.name());
            assertFalse(isIdentity(frame.wholeModelDeltas()[root]), movement.name());
            assertTrue(frame.movementPoseKey().contains(movement.configKey()),
                    movement.name());
        });
    }

    @Test
    void configuredMovementAddsOfficialCameraTrackingAfterTheAuthoredHeadPose() {
        GeometryDocument geometry = officialHeadAndEar();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip locomotion = new AnimationClip("walk");
        locomotion.boneTracks().put("Head", rotation(12.0D, 5.0D, 3.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(locomotion.name(), locomotion), layout, 1.0F, 1.0F);
        NeutralEnvironment looking = new NeutralEnvironment()
                .query("ysm.head_pitch", -25.0D)
                .query("ysm.head_yaw", 40.0D);
        int head = layout.entryForBoneName("Head").auxiliaryIndex();
        int ear = layout.entryForBoneName("ear").auxiliaryIndex();
        Matrix4f expectedTracked = new Matrix4f()
                .rotateZ((float) Math.toRadians(3.0D))
                .rotateY((float) Math.toRadians(35.0D))
                .rotateX((float) Math.toRadians(-37.0D));

        for (MovementAnimationType movement : List.of(
                MovementAnimationType.WALK,
                MovementAnimationType.RUN,
                MovementAnimationType.SNEAK_IDLE,
                MovementAnimationType.SNEAK_MOVE,
                MovementAnimationType.JUMP,
                MovementAnimationType.CREATIVE_FLIGHT,
                MovementAnimationType.ELYTRA_FLIGHT,
                MovementAnimationType.CRAWL_IDLE,
                MovementAnimationType.CRAWL_MOVE)) {
            ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                    0.0D, List.of(locomotion.name()), locomotion.name(), movement,
                    looking, new AnimationControllerProgram.RuntimeState());

            assertTrue(frame.replaceEpicFightPose(), movement.name());
            assertMatrix(expectedTracked, frame.wholeModelDeltas()[head]);
            assertMatrix(expectedTracked, frame.wholeModelDeltas()[ear]);
        }

        Matrix4f expectedAuthoredOnly = new Matrix4f()
                .rotateZ((float) Math.toRadians(3.0D))
                .rotateY((float) Math.toRadians(-5.0D))
                .rotateX((float) Math.toRadians(-12.0D));
        for (MovementAnimationType movement : List.of(
                MovementAnimationType.SWIM,
                MovementAnimationType.WATER_IDLE)) {
            ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                    0.0D, List.of(locomotion.name()), locomotion.name(), movement,
                    looking, new AnimationControllerProgram.RuntimeState());
            assertMatrix(expectedAuthoredOnly, frame.wholeModelDeltas()[head]);
        }

        Matrix4f expectedLadderPitchOnly = new Matrix4f()
                .rotateZ((float) Math.toRadians(3.0D))
                .rotateY((float) Math.toRadians(-5.0D))
                .rotateX((float) Math.toRadians(-37.0D));
        for (MovementAnimationType movement : List.of(
                MovementAnimationType.LADDER_IDLE,
                MovementAnimationType.LADDER_UP,
                MovementAnimationType.LADDER_DOWN)) {
            ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                    0.0D, List.of(locomotion.name()), locomotion.name(), movement,
                    looking, new AnimationControllerProgram.RuntimeState());
            assertMatrix(expectedLadderPitchOnly, frame.wholeModelDeltas()[head]);
            assertMatrix(expectedLadderPitchOnly, frame.wholeModelDeltas()[ear]);
        }
    }

    @Test
    void configuredMovementDoesNotDoubleCameraTrackingAuthoredByYsm() {
        GeometryDocument geometry = officialHeadAndEar();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip locomotion = new AnimationClip("walk");
        AnimationClip.BoneTracks headTracks = new AnimationClip.BoneTracks();
        headTracks.rotation(expressionTrack(
                "ysm.head_pitch", "ysm.head_yaw", "3"));
        locomotion.boneTracks().put("Head", headTracks);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(locomotion.name(), locomotion), layout, 1.0F, 1.0F);
        NeutralEnvironment looking = new NeutralEnvironment()
                .query("ysm.head_pitch", -25.0D)
                .query("ysm.head_yaw", 40.0D);
        int head = layout.entryForBoneName("Head").auxiliaryIndex();
        Matrix4f expectedAuthored = new Matrix4f()
                .rotateZ((float) Math.toRadians(3.0D))
                .rotateY((float) Math.toRadians(-40.0D))
                .rotateX((float) Math.toRadians(25.0D));

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.0D, List.of(locomotion.name()), locomotion.name(),
                MovementAnimationType.WALK, looking,
                new AnimationControllerProgram.RuntimeState());

        assertTrue(frame.replaceEpicFightPose());
        assertMatrix(expectedAuthored, frame.wholeModelDeltas()[head]);
    }

    @Test
    void ladderDoesNotDoublePitchAuthoredByAParentHeadControl() {
        GeometryDocument geometry = wrappedRootAndTail();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip ladder = new AnimationClip("ladder_up");
        AnimationClip.BoneTracks wrapperTracks = new AnimationClip.BoneTracks();
        wrapperTracks.rotation(expressionTrack("ysm.head_pitch", "0", "0"));
        ladder.boneTracks().put("MHead", wrapperTracks);
        ladder.boneTracks().put("Head", rotation(0.0D, 0.0D, 0.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(ladder.name(), ladder), layout, 1.0F, 1.0F);
        NeutralEnvironment looking = new NeutralEnvironment()
                .query("ysm.head_pitch", -25.0D);
        int headWrapper = layout.entryForBoneName("MHead").auxiliaryIndex();
        int head = layout.entryForBoneName("Head").auxiliaryIndex();
        Matrix4f expectedAuthored = new Matrix4f()
                .rotateX((float) Math.toRadians(25.0D));

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.0D, List.of(ladder.name()), ladder.name(),
                MovementAnimationType.LADDER_UP, looking,
                new AnimationControllerProgram.RuntimeState());

        assertMatrix(expectedAuthored, frame.wholeModelDeltas()[headWrapper]);
        assertMatrix(expectedAuthored, frame.wholeModelDeltas()[head]);
    }

    @Test
    void ladderHeadAuthorshipDoesNotTreatRootQueryAsAHeadControl() {
        GeometryDocument geometry = wrappedRootAndTail();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip ladder = new AnimationClip("ladder_up");
        AnimationClip.BoneTracks rootTracks = new AnimationClip.BoneTracks();
        rootTracks.rotation(expressionTrack("ysm.head_pitch", "0", "0"));
        ladder.boneTracks().put("Root", rootTracks);
        ladder.boneTracks().put("Head", rotation(0.0D, 0.0D, 0.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(ladder.name(), ladder), layout, 1.0F, 1.0F);
        NeutralEnvironment looking = new NeutralEnvironment()
                .query("ysm.head_pitch", -25.0D);
        int root = layout.entryForBoneName("Root").auxiliaryIndex();
        int head = layout.entryForBoneName("Head").auxiliaryIndex();

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.0D, List.of(ladder.name()), ladder.name(),
                MovementAnimationType.LADDER_UP, looking,
                new AnimationControllerProgram.RuntimeState());

        assertMatrix(new Matrix4f().rotateX((float) Math.toRadians(25.0D)),
                frame.wholeModelDeltas()[root]);
        assertIdentity(frame.wholeModelDeltas()[head]);
    }

    @Test
    void crawlAppliesTheOfficialTerminalHeadPostLayerWithoutQueryRoll() {
        GeometryDocument geometry = officialCrawlHeadHierarchy();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip crawl = new AnimationClip("climbing");
        crawl.boneTracks().put("Root", rotation(90.0D, 0.0D, 0.0D));
        crawl.boneTracks().put("UpBody",
                rotationExpression("0", "0", "ysm.head_yaw"));
        crawl.boneTracks().put("MHead",
                rotationExpression("ysm.head_pitch", "0", "0"));
        crawl.boneTracks().put("Head",
                rotationExpression("-90", "ysm.head_yaw", "0"));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(crawl.name(), crawl), layout, 1.0F, 1.0F);
        NeutralEnvironment looking = new NeutralEnvironment()
                .query("ysm.head_pitch", -30.0D)
                .query("ysm.head_yaw", 45.0D);
        int headWrapper = layout.entryForBoneName("MHead").auxiliaryIndex();
        int head = layout.entryForBoneName("Head").auxiliaryIndex();
        int face = layout.entryForBoneName("face").auxiliaryIndex();
        int upBody = layout.entryForBoneName("UpBody").auxiliaryIndex();

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.0D, List.of(crawl.name()), crawl.name(),
                MovementAnimationType.CRAWL_IDLE, looking,
                new AnimationControllerProgram.RuntimeState());

        assertTrue(frame.replaceEpicFightPose());
        Matrix4f expectedWrapper = new Matrix4f()
                .rotateX((float) Math.toRadians(-90.0D))
                .rotateZ((float) Math.toRadians(45.0D))
                .rotateX((float) Math.toRadians(30.0D));
        Matrix4f expectedUpBody = new Matrix4f()
                .rotateX((float) Math.toRadians(-90.0D))
                .rotateZ((float) Math.toRadians(45.0D));
        Matrix4f expectedHead = new Matrix4f()
                .rotateY((float) Math.toRadians(45.0D));
        assertMatrix(expectedUpBody, frame.wholeModelDeltas()[upBody]);
        assertMatrix(expectedWrapper, frame.wholeModelDeltas()[headWrapper]);
        assertMatrix(expectedHead, frame.wholeModelDeltas()[head]);
        assertMatrix(expectedHead, frame.wholeModelDeltas()[face]);
    }

    @Test
    void crawlMoveKeepsTheAuthoredHeadZSwayAfterTheOfficialPostLayer() {
        GeometryDocument geometry = officialCrawlHeadHierarchy();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip crawl = new AnimationClip("climb");
        crawl.boneTracks().put("Root", rotation(90.0D, 0.0D, 0.0D));
        crawl.boneTracks().put("MHead",
                rotationExpression("ysm.head_pitch", "0", "0"));
        crawl.boneTracks().put("Head",
                rotationExpression("-90", "ysm.head_yaw", "5"));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(crawl.name(), crawl), layout, 1.0F, 1.0F);
        NeutralEnvironment straightAhead = new NeutralEnvironment()
                .query("ysm.head_pitch", 0.0D)
                .query("ysm.head_yaw", 0.0D);
        int head = layout.entryForBoneName("Head").auxiliaryIndex();

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.0D, List.of(crawl.name()), crawl.name(),
                MovementAnimationType.CRAWL_MOVE, straightAhead,
                new AnimationControllerProgram.RuntimeState());

        assertMatrix(new Matrix4f().rotateY((float) Math.toRadians(5.0D)),
                frame.wholeModelDeltas()[head]);
    }

    @Test
    void crawlPostLayerRetainsPitchWhenALaterHoldResetsMHead() {
        GeometryDocument geometry = officialCrawlHeadHierarchy();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip crawl = new AnimationClip("climbing");
        crawl.boneTracks().put("Root", rotation(90.0D, 0.0D, 0.0D));
        crawl.boneTracks().put("UpBody",
                rotationExpression("0", "0", "ysm.head_yaw"));
        crawl.boneTracks().put("MHead",
                rotationExpression("ysm.head_pitch", "0", "0"));
        crawl.boneTracks().put("Head",
                rotationExpression("-90", "ysm.head_yaw", "0"));
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        hold.boneTracks().put("MHead", rotation(0.0D, 0.0D, 0.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(crawl.name(), crawl, hold.name(), hold),
                layout, 1.0F, 1.0F);
        NeutralEnvironment looking = new NeutralEnvironment()
                .query("ysm.head_pitch", -30.0D)
                .query("ysm.head_yaw", 0.0D);
        int headWrapper = layout.entryForBoneName("MHead").auxiliaryIndex();
        int head = layout.entryForBoneName("Head").auxiliaryIndex();

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.0D, List.of(crawl.name(), hold.name()), crawl.name(),
                MovementAnimationType.CRAWL_IDLE, looking,
                new AnimationControllerProgram.RuntimeState());

        Matrix4f expectedWrapper = new Matrix4f()
                .rotateX((float) Math.toRadians(-90.0D));
        Matrix4f expectedHead = new Matrix4f()
                .rotateX((float) Math.toRadians(-30.0D));
        assertMatrix(expectedWrapper, frame.wholeModelDeltas()[headWrapper]);
        assertMatrix(expectedHead, frame.wholeModelDeltas()[head]);
    }

    @Test
    void configuredMovementAddsOnlyTheCameraAxisMissingFromYsm() {
        GeometryDocument geometry = officialHeadAndEar();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip locomotion = new AnimationClip("walk");
        AnimationClip.BoneTracks headTracks = new AnimationClip.BoneTracks();
        headTracks.rotation(expressionTrack("ysm.head_pitch", "5", "0"));
        locomotion.boneTracks().put("Head", headTracks);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(locomotion.name(), locomotion), layout, 1.0F, 1.0F);
        NeutralEnvironment looking = new NeutralEnvironment()
                .query("ysm.head_pitch", -25.0D)
                .query("ysm.head_yaw", 40.0D);
        int head = layout.entryForBoneName("Head").auxiliaryIndex();
        Matrix4f expected = new Matrix4f()
                .rotateY((float) Math.toRadians(35.0D))
                .rotateX((float) Math.toRadians(25.0D));

        ParallelAnimationProgram.Frame frame = program.sampleMovementAt(
                0.0D, List.of(locomotion.name()), locomotion.name(),
                MovementAnimationType.WALK, looking,
                new AnimationControllerProgram.RuntimeState());

        assertMatrix(expected, frame.wholeModelDeltas()[head]);
    }

    @Test
    void itemSwitchKeepsAStationaryOnceMainCyclingAsItsBodyBase() {
        GeometryDocument geometry = handPropGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip idle = new AnimationClip("idle");
        idle.duration(1.0F);
        idle.playback(AnimationClip.Playback.ONCE);
        AnimationClip.BoneTracks root = new AnimationClip.BoneTracks();
        root.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 40.0D));
        idle.boneTracks().put("Root", root);
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        AnimationClip.BoneTracks arm = new AnimationClip.BoneTracks();
        arm.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 50.0D));
        hold.boneTracks().put("RightArm", arm);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(idle.name(), idle, hold.name(), hold),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleItemSwitchAt(
                1.25D, List.of(idle.name(), hold.name()), idle.name(), null,
                Set.of(InteractionHand.MAIN_HAND),
                Set.of(InteractionHand.MAIN_HAND), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        int rootIndex = layout.entryForBoneName("Root").auxiliaryIndex();

        assertTrue(frame.replaceEpicFightPose());
        assertFalse(isIdentity(frame.wholeModelDeltas()[rootIndex]),
                "official main-state playback must cycle even while stationary");
    }

    @Test
    void itemSwitchComposesOfficialHoldControllerSlotsWithoutACustomProp() {
        GeometryDocument geometry = handPropGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip idle = new AnimationClip("idle");
        idle.boneTracks().put("Root", rotation(0.0D, 0.0D, 5.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        AnimationClip.BoneTracks holdArm = new AnimationClip.BoneTracks();
        holdArm.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 40.0D));
        hold.boneTracks().put("RightArm", holdArm);
        AnimationClip postHoldPose = new AnimationClip("post_hold_pose");
        postHoldPose.boneTracks().put(
                "RightArm", rotation(0.0D, 0.0D, 95.0D));
        AnimationController postHold = constantController(
                "player.post_hold", postHoldPose);
        Map<String, AnimationClip> clips = Map.of(
                idle.name(), idle, hold.name(), hold,
                postHoldPose.name(), postHoldPose);
        ParallelAnimationProgram withoutController = new ParallelAnimationProgram(
                geometry, clips, layout, 1.0F, 1.0F);
        ParallelAnimationProgram withController = new ParallelAnimationProgram(
                geometry, clips, Map.of(postHold.name(), postHold),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame direct = withoutController.sampleItemSwitchAt(
                0.25D, List.of(idle.name(), hold.name()), idle.name(), null,
                Set.of(InteractionHand.MAIN_HAND),
                Set.of(InteractionHand.MAIN_HAND), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        ParallelAnimationProgram.Frame composed = withController.sampleItemSwitchAt(
                0.25D, List.of(idle.name(), hold.name()), idle.name(), null,
                Set.of(InteractionHand.MAIN_HAND),
                Set.of(InteractionHand.MAIN_HAND), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        int rightArm = layout.entryForBoneName("RightArm").auxiliaryIndex();

        assertTrue(composed.replaceEpicFightPose());
        assertFalse(matrixEquals(direct.wholeModelDeltas()[rightArm],
                        composed.wholeModelDeltas()[rightArm]),
                "post-HOLD must join the temporary official full-body hierarchy");
    }

    @Test
    void controllerMajorTransitionStartsAZeroDurationHoldSwitchOnlyOnce() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip idle = new AnimationClip("idle");
        idle.boneTracks().put("Root", rotation(0.0D, 0.0D, 5.0D));
        AnimationClip directHold = new AnimationClip("hold_mainhand:sword");
        directHold.boneTracks().put(
                "RightHandLocator", rotation(0.0D, 0.0D, 20.0D));
        AnimationClip transition = new AnimationClip("idle_to_fight");
        AnimationClip.BoneTracks transitionRoot = new AnimationClip.BoneTracks();
        transitionRoot.rotation(linearTrack(0.75F,
                0.0D, 0.0D, 0.0D, 0.0D, 45.0D, 0.0D));
        transition.boneTracks().put("Root", transitionRoot);
        AnimationClip.BoneTracks transitionUpper = new AnimationClip.BoneTracks();
        transitionUpper.rotation(linearTrack(0.75F,
                0.0D, 0.0D, 0.0D, 30.0D, 0.0D, 0.0D));
        transition.boneTracks().put("UpBody", transitionUpper);
        AnimationClip steady = new AnimationClip("fight_idle");
        AnimationClip.BoneTracks steadyRoot = new AnimationClip.BoneTracks();
        steadyRoot.rotation(linearTrack(5.0F,
                0.0D, 0.0D, 0.0D, 0.0D, 90.0D, 0.0D));
        steady.boneTracks().put("Root", steadyRoot);

        AnimationController.State waiting = new AnimationController.State(
                "waiting", List.of(), List.of(
                new AnimationController.Transition("transition", "v.holding")),
                List.of(), List.of(),
                new AnimationController.BlendTransition(0.0F, List.of()), false);
        AnimationController.State entering = new AnimationController.State(
                "transition", List.of(new AnimationController.AnimationReference(
                transition.name(), "1")), List.of(
                new AnimationController.Transition(
                        "steady", "q.all_animations_finished")),
                List.of(), List.of(),
                new AnimationController.BlendTransition(0.0F, List.of()), false);
        AnimationController.State holding = new AnimationController.State(
                "steady", List.of(new AnimationController.AnimationReference(
                steady.name(), "1")), List.of(), List.of(), List.of(),
                new AnimationController.BlendTransition(0.0F, List.of()), false);
        AnimationController postHold = new AnimationController(
                "player.post_hold", "waiting", Map.of(
                "waiting", waiting, "transition", entering, "steady", holding));
        Map<String, AnimationClip> clips = Map.of(
                idle.name(), idle, directHold.name(), directHold,
                transition.name(), transition, steady.name(), steady);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, clips, Map.of(postHold.name(), postHold),
                layout, 1.0F, 1.0F);
        assertEquals(0.0F, program.itemSwitchDuration(directHold.name()), 0.00001F);
        assertEquals(0.75F,
                program.controllerItemSwitchDuration(transition.name()), 0.00001F);

        AnimationControllerProgram controllerProgram = new AnimationControllerProgram(
                Map.of(postHold.name(), postHold), Map.of(
                transition.name(), new AnimationControllerProgram.ClipInfo(
                        0.75F, AnimationClip.Playback.HOLD_LAST_FRAME),
                steady.name(), new AnimationControllerProgram.ClipInfo(
                        5.0F, AnimationClip.Playback.REPEAT)),
                Set.of(postHold.name()));
        AnimationControllerProgram.RuntimeState controllerState =
                new AnimationControllerProgram.RuntimeState();
        NeutralEnvironment environment = new NeutralEnvironment();
        environment.writeVariable(ExpressionEngine.slot("v.holding"), 1.0D);
        AutomaticAnimationSelector.ActiveClip main =
                new AutomaticAnimationSelector.ActiveClip(idle.name(), 0.0D, false);
        AutomaticAnimationSelector.ActiveClip restarted =
                new AutomaticAnimationSelector.ActiveClip(
                        directHold.name(), 0.0D, true);
        List<AutomaticAnimationSelector.ActiveClip> automatic =
                List.of(main, restarted);
        ParallelAnimationProgram.ItemSwitchState switchState =
                new ParallelAnimationProgram.ItemSwitchState();
        program.observeItemSwitchEdges(automatic,
                Set.of(InteractionHand.MAIN_HAND), 0.0D, false, switchState);

        AnimationControllerProgram.Selection initialized =
                controllerProgram.selectObserved(
                        0.0D, environment, controllerState, ignored -> false);
        assertTrue(initialized.outputActive().isEmpty());
        assertNull(program.updateItemSwitchPose(
                automatic, initialized.allActive(), main, null,
                Set.of(InteractionHand.MAIN_HAND), 0.0D, false, switchState),
                "pending alone must not claim the complete body pose");

        AnimationControllerProgram.Selection transitioned =
                controllerProgram.selectObserved(
                        0.05D, environment, controllerState, ignored -> false);
        assertTrue(transitioned.outputActive().isEmpty());
        assertEquals(List.of(transition.name()), transitioned.allActive().stream()
                .map(AnimationControllerProgram.ActiveAnimation::name).toList());
        assertNull(program.updateItemSwitchPose(
                automatic, transitioned.allActive(), main, null, Set.of(),
                0.05D, false, switchState),
                "disabled/unknown display must keep observation without rendering");
        ParallelAnimationProgram.ItemSwitchPose caughtUp =
                program.updateItemSwitchPose(
                        automatic, transitioned.allActive(), main, null,
                        Set.of(InteractionHand.MAIN_HAND), 0.4D,
                        false, switchState);
        assertNotNull(caughtUp,
                "enabling display inside the controller window must catch up");

        AnimationControllerProgram.Selection steadySelection =
                controllerProgram.selectObserved(
                        0.81D, environment, controllerState, ignored -> true);
        assertEquals(List.of(steady.name()), steadySelection.allActive().stream()
                .map(AnimationControllerProgram.ActiveAnimation::name).toList());
        assertNull(program.updateItemSwitchPose(
                automatic, steadySelection.allActive(), main, null,
                Set.of(InteractionHand.MAIN_HAND), 0.81D,
                false, switchState),
                "the later steady instance must not extend the switch window");

        AnimationControllerProgram.RuntimeState renderControllerState =
                new AnimationControllerProgram.RuntimeState();
        program.sampleItemSwitchAt(0.0D,
                List.of(idle.name(), directHold.name()), idle.name(), null,
                Set.of(InteractionHand.MAIN_HAND),
                Set.of(InteractionHand.MAIN_HAND), environment,
                renderControllerState);
        program.sampleItemSwitchAt(0.05D,
                List.of(idle.name(), directHold.name()), idle.name(), null,
                Set.of(InteractionHand.MAIN_HAND),
                Set.of(InteractionHand.MAIN_HAND), environment,
                renderControllerState);
        ParallelAnimationProgram.Frame rendered = program.sampleItemSwitchAt(
                0.4D, List.of(idle.name(), directHold.name()), idle.name(), null,
                Set.of(InteractionHand.MAIN_HAND),
                Set.of(InteractionHand.MAIN_HAND), environment,
                renderControllerState);
        assertFalse(isIdentity(rendered.wholeModelDeltas()[
                layout.entryForBoneName("Root").auxiliaryIndex()]));
        assertFalse(isIdentity(rendered.wholeModelDeltas()[
                layout.entryForBoneName("UpBody").auxiliaryIndex()]));
    }

    @Test
    void itemSwitchUsesTheLastMajorPoseKeyAndHonorsDisplayPreferences() {
        GeometryDocument geometry = handPropGeometry();
        AnimationClip idle = new AnimationClip("idle");
        idle.boneTracks().put("Root", rotation(0.0D, 0.0D, 1.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        hold.duration(1000.0F);
        AnimationClip.BoneTracks arm = new AnimationClip.BoneTracks();
        arm.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 50.0D));
        hold.boneTracks().put("RightArm", arm);
        AnimationClip.BoneTracks prop = new AnimationClip.BoneTracks();
        prop.rotation(linearTrack(5.0F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 90.0D));
        hold.boneTracks().put("custom_prop", prop);
        AnimationClip instant = new AnimationClip("hold_offhand:sword");
        instant.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 10.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(idle.name(), idle, hold.name(), hold,
                instant.name(), instant), AuxiliaryBoneLayout.create(geometry),
                1.0F, 1.0F);
        assertEquals(0.5F, program.itemSwitchDuration(hold.name()), 0.00001F);
        assertEquals(0.0F, program.itemSwitchDuration(instant.name()), 0.00001F);

        AutomaticAnimationSelector.ActiveClip main =
                new AutomaticAnimationSelector.ActiveClip(
                        idle.name(), 8.0D, false);
        AutomaticAnimationSelector.ActiveClip restarted =
                new AutomaticAnimationSelector.ActiveClip(
                        hold.name(), 0.0D, true);
        ParallelAnimationProgram.ItemSwitchState disabled =
                new ParallelAnimationProgram.ItemSwitchState();
        assertNull(program.updateItemSwitchPose(
                List.of(main, restarted), main, null, Set.of(), 8.0D,
                false, disabled),
                "disabled YSM held-item display must disable the switch pose");

        ParallelAnimationProgram.ItemSwitchState enabled =
                new ParallelAnimationProgram.ItemSwitchState();
        assertNotNull(program.updateItemSwitchPose(
                List.of(main, restarted), main, null,
                Set.of(InteractionHand.MAIN_HAND), 8.0D, false, enabled));
        AutomaticAnimationSelector.ActiveClip continuing =
                new AutomaticAnimationSelector.ActiveClip(
                        hold.name(), 0.49D, false);
        assertNotNull(program.updateItemSwitchPose(
                List.of(main, continuing), main, null,
                Set.of(InteractionHand.MAIN_HAND), 8.49D, false, enabled));
        assertTrue(enabled.hasPoseOwnershipPotential(
                        Set.of(InteractionHand.MAIN_HAND), 8.51D),
                "pre-render ownership must not drop before the exit state is sampled");
        assertNull(program.updateItemSwitchPose(
                List.of(main, new AutomaticAnimationSelector.ActiveClip(
                        hold.name(), 0.51D, false)), main, null,
                Set.of(InteractionHand.MAIN_HAND), 8.51D, false, enabled));
        assertTrue(enabled.hasPoseOwnershipPotential(
                        Set.of(InteractionHand.MAIN_HAND), 8.55D),
                "outer yaw and locator ownership must survive the three-tick exit blend");
        assertFalse(enabled.hasPoseOwnershipPotential(
                        Set.of(InteractionHand.MAIN_HAND), 8.66D),
                "exit ownership must end with the body blend");

        ParallelAnimationProgram.ItemSwitchState delayed =
                new ParallelAnimationProgram.ItemSwitchState();
        assertNull(program.updateItemSwitchPose(
                List.of(main, restarted), main, null, Set.of(), 9.0D,
                false, delayed));
        ParallelAnimationProgram.ItemSwitchPose caughtUp =
                program.updateItemSwitchPose(
                        List.of(main, new AutomaticAnimationSelector.ActiveClip(
                                hold.name(), 0.25D, false)), main, null,
                        Set.of(InteractionHand.MAIN_HAND), 9.25D,
                        false, delayed);
        assertNotNull(caughtUp,
                "a delayed multiplayer ON snapshot must retain the HOLD edge");
        assertTrue(caughtUp.hands().contains(InteractionHand.MAIN_HAND));
    }

    @Test
    void itemSwitchUsesSeparatePoliciesForAuthoredAndOrdinaryItems() {
        assertTrue(ParallelAnimationProgram.usesResolvedItemSwitchAnimation(
                true, true, false),
                "an authored replacement must follow the held-item model setting");
        assertFalse(ParallelAnimationProgram.usesResolvedItemSwitchAnimation(
                true, false, true),
                "the ordinary-item setting must not revive a disabled replacement");
        assertTrue(ParallelAnimationProgram.usesResolvedItemSwitchAnimation(
                false, false, true),
                "an ordinary Epic Fight item must follow the independent switch setting");
        assertFalse(ParallelAnimationProgram.usesResolvedItemSwitchAnimation(
                false, true, false),
                "the held-item model setting must not enable an ordinary switch pose");

        assertTrue(ParallelAnimationProgram.keepsHeldItemHoldClip(true, false),
                "an enabled authored replacement keeps its persistent HOLD layer");
        assertTrue(ParallelAnimationProgram.keepsHeldItemHoldClip(false, true),
                "an ordinary item's HOLD layer is evaluated during its equip window");
        assertFalse(ParallelAnimationProgram.keepsHeldItemHoldClip(false, false),
                "an ordinary HOLD layer must not leak pose or effect output outside that window");
        assertTrue(ParallelAnimationProgram.keepsHeldItemHoldClip(
                        false, false, true),
                "configured YSM movement keeps the official ordinary HOLD body layer");
    }

    @Test
    void everyHeldItemControllerSlotFollowsTheResolvedPolicyOwner() {
        Set<InteractionHand> offHand = Set.of(InteractionHand.OFF_HAND);

        assertFalse(ParallelAnimationProgram.keepsHeldItemControllerOutputs(
                        false, false, offHand, Set.of(), false),
                "ordinary hold_offhand output must not leak outside a switch window");
        assertFalse(ParallelAnimationProgram.keepsHeldItemControllerOutputs(
                        false, false, offHand, Set.of(InteractionHand.MAIN_HAND), true),
                "the other hand's switch setting must not enable this controller");
        assertTrue(ParallelAnimationProgram.keepsHeldItemControllerOutputs(
                        false, false, offHand, offHand, true),
                "an ordinary held-item controller is enabled only during its resolved switch");
        assertTrue(ParallelAnimationProgram.keepsHeldItemControllerOutputs(
                        true, true, offHand, Set.of(), false),
                "a configured model-authored replacement retains its controller");
        assertFalse(ParallelAnimationProgram.keepsHeldItemControllerOutputs(
                        true, false, offHand, offHand, false),
                "a disabled model-authored replacement must not leak controller output");
        assertTrue(ParallelAnimationProgram.keepsHeldItemControllerOutputs(
                        false, false, Set.of(), Set.of(), false),
                "unrelated controllers remain unaffected");
    }

    @Test
    void itemSwitchKeyTracksStaggeredHandsAndDisplayMembership() {
        GeometryDocument geometry = handPropGeometry();
        AnimationClip idle = new AnimationClip("idle");
        idle.boneTracks().put("Root", rotation(0.0D, 0.0D, 1.0D));
        AnimationClip mainHold = new AnimationClip("hold_mainhand:sword");
        AnimationClip.BoneTracks shortArm = new AnimationClip.BoneTracks();
        shortArm.rotation(linearTrack(0.25F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 30.0D));
        mainHold.boneTracks().put("RightArm", shortArm);
        AnimationClip offHold = new AnimationClip("hold_offhand:sword");
        AnimationClip.BoneTracks longArm = new AnimationClip.BoneTracks();
        longArm.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 60.0D));
        offHold.boneTracks().put("RightArm", longArm);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(idle.name(), idle, mainHold.name(), mainHold,
                offHold.name(), offHold), AuxiliaryBoneLayout.create(geometry),
                1.0F, 1.0F);
        ParallelAnimationProgram.ItemSwitchState state =
                new ParallelAnimationProgram.ItemSwitchState();
        AutomaticAnimationSelector.ActiveClip main =
                new AutomaticAnimationSelector.ActiveClip(idle.name(), 2.0D, false);
        Set<InteractionHand> both = Set.of(
                InteractionHand.MAIN_HAND, InteractionHand.OFF_HAND);

        ParallelAnimationProgram.ItemSwitchPose started = program.updateItemSwitchPose(
                List.of(main,
                        new AutomaticAnimationSelector.ActiveClip(
                                mainHold.name(), 0.0D, true),
                        new AutomaticAnimationSelector.ActiveClip(
                                offHold.name(), 0.0D, true)),
                main, null, both, 2.0D, false, state);
        assertNotNull(started);
        ParallelAnimationProgram.ItemSwitchPose mainExpired =
                program.updateItemSwitchPose(
                        List.of(main,
                                new AutomaticAnimationSelector.ActiveClip(
                                        mainHold.name(), 0.3D, false),
                                new AutomaticAnimationSelector.ActiveClip(
                                        offHold.name(), 0.3D, false)),
                        main, null, both, 2.3D, false, state);
        assertNotNull(mainExpired);
        assertEquals(Set.of(InteractionHand.OFF_HAND), mainExpired.hands());
        assertFalse(started.key().equals(mainExpired.key()),
                "expiry of only one hand must start an ownership blend");

        ParallelAnimationProgram.ItemSwitchPose mainDisplayDisabled =
                program.updateItemSwitchPose(
                        List.of(main,
                                new AutomaticAnimationSelector.ActiveClip(
                                        mainHold.name(), 0.31D, false),
                                new AutomaticAnimationSelector.ActiveClip(
                                        offHold.name(), 0.31D, false)),
                        main, null, Set.of(InteractionHand.OFF_HAND),
                        2.31D, false, state);
        assertNotNull(mainDisplayDisabled);
        assertFalse(mainExpired.key().equals(mainDisplayDisabled.key()),
                "the set of composed enabled HOLD layers belongs in the key");
    }

    @Test
    void epicFightActionCancelsAnItemSwitchUntilANewHoldRestart() {
        GeometryDocument geometry = handPropGeometry();
        AnimationClip idle = new AnimationClip("idle");
        idle.boneTracks().put("Root", rotation(0.0D, 0.0D, 1.0D));
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        AnimationClip.BoneTracks arm = new AnimationClip.BoneTracks();
        arm.rotation(linearTrack(0.5F,
                0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 60.0D));
        hold.boneTracks().put("RightArm", arm);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(idle.name(), idle, hold.name(), hold),
                AuxiliaryBoneLayout.create(geometry), 1.0F, 1.0F);
        ParallelAnimationProgram.ItemSwitchState state =
                new ParallelAnimationProgram.ItemSwitchState();
        AutomaticAnimationSelector.ActiveClip main =
                new AutomaticAnimationSelector.ActiveClip(
                        idle.name(), 4.0D, false);
        AutomaticAnimationSelector.ActiveClip restarted =
                new AutomaticAnimationSelector.ActiveClip(
                        hold.name(), 0.0D, true);
        Set<InteractionHand> enabled = Set.of(InteractionHand.MAIN_HAND);

        assertNotNull(program.updateItemSwitchPose(
                List.of(main, restarted), main, null, enabled,
                4.0D, false, state));
        AutomaticAnimationSelector.ActiveClip continuing =
                new AutomaticAnimationSelector.ActiveClip(
                        hold.name(), 0.1D, false);
        assertNull(program.updateItemSwitchPose(
                List.of(main, continuing), main, null, enabled,
                4.1D, true, state));
        assertNull(program.updateItemSwitchPose(
                List.of(main, continuing), main, null, enabled,
                4.11D, false, state));
        assertNotNull(program.updateItemSwitchPose(
                List.of(main, new AutomaticAnimationSelector.ActiveClip(
                        hold.name(), 0.0D, true)), main, null, enabled,
                4.2D, false, state));
    }

    @Test
    void effectOnlyBowUseKeepsEpicPoseAndAnimatesThePrivateEffect() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_bow", hidden);
        AnimationClip useEffect = new AnimationClip("use_mainhand:bow");
        useEffect.boneTracks().put("RightArm", rotation(-65.0D, 10.0D, 0.0D));
        useEffect.boneTracks().put("custom_bow", rotation(0.0D, 25.0D, 0.0D));
        useEffect.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, useEffect.name(), useEffect),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleAutomaticAt(
                0.0D, List.of(useEffect.name()), new NeutralEnvironment()
                        .query("ysm.head_pitch", -25.0D)
                        .query("ysm.head_yaw", 40.0D));
        int effect = layout.entryForBoneName("custom_bow").auxiliaryIndex();
        int rightArm = layout.entryForBoneName("RightArm").auxiliaryIndex();

        assertFalse(frame.replaceEpicFightPose());
        assertIdentity(frame.wholeModelDeltas()[
                layout.entryForBoneName("Head").auxiliaryIndex()]);
        assertFalse(frame.customFullBodyPose());
        assertTrue(frame.replaceEpicFightAnchors()[effect]);
        assertEquals(HumanoidRig.LEFT_TOOL, frame.heldItemAnchorJoints()[effect]);
        assertTrue(frame.suppressParallelDeltas()[effect]);
        assertIdentity(frame.parallelDeltas()[rightArm]);
        assertFalse(isIdentity(frame.heldItemDeltas()[effect]));
        assertEquals(6.0F, frame.heldItemDeltas()[effect].m30, 0.0001F);
        assertFalse(frame.hiddenBones().contains("custom_bow"));
    }

    @Test
    void ordinaryParallelControllerKeepsCustomBowPropAndMajorBonesInTheFullBodyPose() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip pre = hiddenCustomBow();
        AnimationClip hold = customBowHold();
        AnimationClip use = new AnimationClip("use_mainhand:bow");
        use.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 15.0D));
        use.boneTracks().put("Head", rotation(0.0D, 0.0D, 5.0D));
        use.boneTracks().put("custom_bow", rotation(0.0D, 0.0D, 10.0D));
        use.boneTracks().get("custom_bow").scale(constantTrack(1.0D, 1.0D, 1.0D));
        AnimationClip parallelPose = new AnimationClip("custom.pose");
        parallelPose.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 35.0D));
        parallelPose.boneTracks().put("Head", rotation(0.0D, 0.0D, -25.0D));
        parallelPose.boneTracks().put("custom_bow", rotation(0.0D, 0.0D, 75.0D));
        AnimationController controller = constantController("player.parallel_prop", parallelPose);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, hold.name(), hold,
                use.name(), use, parallelPose.name(), parallelPose),
                Map.of(controller.name(), controller), layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleAutomaticAndControllersAt(
                0.0D, List.of(hold.name(), use.name()), new NeutralEnvironment(),
                new AnimationControllerProgram.RuntimeState());
        int rightArm = layout.entryForBoneName("RightArm").auxiliaryIndex();
        int head = layout.entryForBoneName("Head").auxiliaryIndex();
        int prop = layout.entryForBoneName("custom_bow").auxiliaryIndex();

        assertTrue(frame.replaceEpicFightPose());
        assertTrue(frame.customFullBodyPose());
        assertFalse(frame.replaceEpicFightAnchors()[prop]);
        assertEquals(-1, frame.heldItemAnchorJoints()[prop]);
        assertTrue(frame.suppressParallelDeltas()[prop]);
        assertFalse(frame.hiddenBones().contains("custom_bow"));
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(35.0D)),
                frame.wholeModelDeltas()[rightArm]);
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(-25.0D)),
                frame.wholeModelDeltas()[head]);
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(35.0D))
                        .rotateZ((float) Math.toRadians(75.0D)),
                frame.wholeModelDeltas()[prop]);
        assertIdentity(frame.heldItemDeltas()[prop]);
        assertIdentity(frame.parallelDeltas()[rightArm]);
        assertIdentity(frame.parallelDeltas()[head]);
        assertIdentity(frame.parallelDeltas()[prop]);
    }

    @Test
    void usesOneCompleteYsmPoseWhileDrawingACustomBow() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_bow", hidden);
        AnimationClip.BoneTracks hiddenCircle = new AnimationClip.BoneTracks();
        hiddenCircle.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("magic_circle", hiddenCircle);

        AnimationClip hold = new AnimationClip("hold_mainhand:bow");
        hold.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 15.0D));
        hold.boneTracks().put("RightForeArm", rotation(0.0D, 0.0D, 22.0D));
        hold.boneTracks().put("custom_bow", rotation(0.0D, 0.0D, 5.0D));
        hold.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));

        AnimationClip differentHold = new AnimationClip("hold_mainhand:bow");
        differentHold.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 15.0D));
        differentHold.boneTracks().put("RightForeArm",
                rotation(0.0D, 0.0D, 122.0D));
        differentHold.boneTracks().put("custom_bow",
                rotation(0.0D, 0.0D, 5.0D));
        differentHold.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));

        AnimationClip use = new AnimationClip("use_mainhand:bow");
        use.boneTracks().put("AllBody", rotation(0.0D, 20.0D, 0.0D));
        use.boneTracks().put("UpBody", rotation(10.0D, 0.0D, 0.0D));
        use.boneTracks().put("Head", rotation(-5.0D, 0.0D, 0.0D));
        use.boneTracks().put("RightArm", rotation(-65.0D, 10.0D, 0.0D));
        use.boneTracks().put("LeftArm", rotation(-80.0D, -15.0D, 0.0D));
        use.boneTracks().put("custom_bow", rotation(0.0D, 25.0D, 0.0D));
        use.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));
        use.boneTracks().put("magic_circle", rotation(0.0D, 0.0D, 45.0D));
        use.boneTracks().get("magic_circle")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));
        AnimationClip sneak = new AnimationClip("sneak");
        sneak.boneTracks().put("DownBody", rotation(0.0D, 0.0D, 12.0D));
        sneak.boneTracks().put("RightLeg", rotation(15.0D, 0.0D, 0.0D));

        AnimationClip postMainPose = new AnimationClip("post_main_pose");
        postMainPose.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 122.0D));
        AnimationController.State postMainState = new AnimationController.State(
                "default", List.of(new AnimationController.AnimationReference(
                postMainPose.name(), "1")), List.of(), List.of(), List.of(),
                new AnimationController.BlendTransition(0.0F, List.of()), false);
        AnimationController postMainController = new AnimationController(
                "player.post_main", "default",
                Map.of("default", postMainState));

        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, sneak.name(), sneak,
                hold.name(), hold, use.name(), use),
                layout, 1.0F, 1.0F);
        ParallelAnimationProgram programWithDifferentHold = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, sneak.name(), sneak,
                differentHold.name(), differentHold, use.name(), use),
                layout, 1.0F, 1.0F);
        ParallelAnimationProgram programWithPostMain = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, sneak.name(), sneak,
                hold.name(), hold, use.name(), use,
                postMainPose.name(), postMainPose),
                Map.of(postMainController.name(), postMainController),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame held = program.sampleAutomaticAt(
                0.0D, List.of(hold.name()), new NeutralEnvironment());
        int prop = layout.entryForBoneName("custom_bow").auxiliaryIndex();
        int circle = layout.entryForBoneName("magic_circle").auxiliaryIndex();
        int rightArm = layout.entryForBoneName("RightArm").auxiliaryIndex();
        assertEquals(HumanoidRig.RIGHT_TOOL, held.heldItemAnchorJoints()[prop]);
        assertFalse(held.replaceEpicFightAnchors()[rightArm]);

        ParallelAnimationProgram.Frame drawing = program.sampleAutomaticAt(
                0.0D, List.of(sneak.name(), hold.name(), use.name()),
                new NeutralEnvironment());
        for (String bone : List.of("Root", "AllBody", "UpBody", "Head",
                "RightArm", "RightForeArm", "RightHand", "LeftArm", "LeftForeArm",
                "LeftHand", "DownBody", "RightLeg", "custom_bow")) {
            int auxiliary = layout.entryForBoneName(bone).auxiliaryIndex();
            assertFalse(drawing.replaceEpicFightAnchors()[auxiliary], bone);
            assertEquals(-1, drawing.heldItemAnchorJoints()[auxiliary], bone);
        }
        assertTrue(drawing.replaceEpicFightPose());
        assertTrue(drawing.customFullBodyPose());
        assertFalse(isIdentity(drawing.wholeModelDeltas()[
                layout.entryForBoneName("AllBody").auxiliaryIndex()]));
        assertFalse(isIdentity(drawing.wholeModelDeltas()[rightArm]));
        assertFalse(isIdentity(drawing.wholeModelDeltas()[
                layout.entryForBoneName("RightLeg").auxiliaryIndex()]));
        assertFalse(isIdentity(drawing.wholeModelDeltas()[prop]));
        assertTrue(drawing.suppressParallelDeltas()[prop]);
        assertFalse(drawing.suppressParallelDeltas()[rightArm]);
        assertIdentity(drawing.parallelDeltas()[circle]);
        assertFalse(isIdentity(drawing.wholeModelDeltas()[circle]));
        assertFalse(drawing.hiddenBones().contains("magic_circle"));

        ParallelAnimationProgram.Frame differentDrawing =
                programWithDifferentHold.sampleAutomaticAt(
                        0.0D, List.of(sneak.name(), differentHold.name(), use.name()),
                        new NeutralEnvironment());
        int rightForeArm = layout.entryForBoneName("RightForeArm").auxiliaryIndex();
        assertMatrixEquals(drawing.wholeModelDeltas()[rightForeArm],
                differentDrawing.wholeModelDeltas()[rightForeArm]);

        ParallelAnimationProgram.Frame controllerDrawing =
                programWithPostMain.sampleAutomaticAndControllersAt(
                        0.0D, List.of(sneak.name(), hold.name(), use.name()),
                        new NeutralEnvironment(),
                        new AnimationControllerProgram.RuntimeState());
        assertMatrixEquals(drawing.wholeModelDeltas()[rightArm],
                controllerDrawing.wholeModelDeltas()[rightArm]);
    }

    @Test
    void customBowAddsTerminalHeadPostAfterUseAndParallelWithoutQueryRoll() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone neck = new GeometryDocument.Bone("AllHead");
        GeometryDocument.Bone movingHead = new GeometryDocument.Bone("MHead");
        neck.parentName("UpBody");
        movingHead.parentName("AllHead");
        for (GeometryDocument.Bone bone : bowUpperBodyGeometry().bones().values()) {
            if (bone.name().equals("Head")) {
                geometry.add(neck);
                geometry.add(movingHead);
                bone.parentName("MHead");
            }
            geometry.add(bone);
        }
        geometry.linkHierarchy();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip pre = hiddenCustomBow();
        AnimationClip hold = customBowHold();
        AnimationClip use = new AnimationClip("use_mainhand:bow");
        use.boneTracks().put("custom_bow", hold.boneTracks().get("custom_bow"));
        use.boneTracks().put("AllHead", rotation(0.0D, 0.0D, 7.0D));
        use.boneTracks().put("MHead", rotation(11.0D, 0.0D, 0.0D));
        use.boneTracks().put("Head",
                rotationExpression("30", "20 + ysm.head_yaw", "15"));
        AnimationClip parallel = new AnimationClip("parallel0");
        parallel.boneTracks().put("Head",
                rotationExpression("30", "20 + ysm.head_yaw", "15"));
        int neckIndex = layout.entryForBoneName("AllHead").auxiliaryIndex();
        int movingIndex = layout.entryForBoneName("MHead").auxiliaryIndex();
        int head = layout.entryForBoneName("Head").auxiliaryIndex();
        Matrix4f expectedNeck = new Matrix4f().rotateZ((float) Math.toRadians(7));
        Matrix4f expectedMoving = new Matrix4f(expectedNeck)
                .rotateX((float) Math.toRadians(-11));

        for (boolean withParallel : List.of(false, true)) {
            ParallelAnimationProgram program = new ParallelAnimationProgram(
                    geometry, withParallel
                    ? Map.of(pre.name(), pre, hold.name(), hold, use.name(), use,
                    parallel.name(), parallel)
                    : Map.of(pre.name(), pre, hold.name(), hold, use.name(), use),
                    layout, 1.0F, 1.0F);
            for (double pitch : new double[]{-25, 0, 30}) {
                for (double yaw : new double[]{-45, 0, 50}) {
                    ParallelAnimationProgram.Frame frame = program.sampleAutomaticAt(
                            0.0D, List.of(hold.name(), use.name()),
                            new NeutralEnvironment().query("ysm.head_pitch", pitch)
                                    .query("ysm.head_yaw", yaw));
                    assertTrue(frame.replaceEpicFightPose());
                    assertMatrix(expectedNeck, frame.wholeModelDeltas()[neckIndex]);
                    assertMatrix(expectedMoving, frame.wholeModelDeltas()[movingIndex]);
                    assertMatrix(new Matrix4f(expectedMoving)
                                    .rotateZ((float) Math.toRadians(15))
                                    .rotateY((float) Math.toRadians(-20))
                                    .rotateX((float) Math.toRadians(-30 + pitch)),
                            frame.wholeModelDeltas()[head]);
                }
            }
        }
    }

    @Test
    void customBowAddsBothHeadAxesEvenWhenTheAuthoredPitchUsesTheQuery() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip pre = hiddenCustomBow();
        AnimationClip hold = customBowHold();
        AnimationClip use = new AnimationClip("use_mainhand:bow");
        use.boneTracks().put("custom_bow", hold.boneTracks().get("custom_bow"));
        use.boneTracks().put("Head",
                rotationExpression("10 + ysm.head_pitch", "20 + ysm.head_yaw", "15"));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, hold.name(), hold, use.name(), use),
                layout, 1.0F, 1.0F);
        ParallelAnimationProgram.Frame frame = program.sampleAutomaticAt(
                0.0D, List.of(use.name()), new NeutralEnvironment()
                        .query("ysm.head_pitch", -25).query("ysm.head_yaw", 40));

        assertTrue(frame.replaceEpicFightPose());
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(15))
                        .rotateY((float) Math.toRadians(-20))
                        .rotateX((float) Math.toRadians(-10)),
                frame.wholeModelDeltas()[layout.entryForBoneName("Head").auxiliaryIndex()]);
    }

    @Test
    void bowReleaseAndFinalOwnershipSnapshotsApplyHeadPostExactlyOnce() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        AnimationClip pre = hiddenCustomBow();
        AnimationClip hold = customBowHold();
        AnimationClip use = new AnimationClip("use_mainhand:bow");
        use.boneTracks().put("custom_bow", hold.boneTracks().get("custom_bow"));
        use.boneTracks().put("Head", rotationExpression("30", "20 + ysm.head_yaw", "15"));
        AnimationClip release = new AnimationClip("swing:bow");
        release.boneTracks().put("custom_bow", hold.boneTracks().get("custom_bow"));
        release.boneTracks().put("Head", rotation(5, -10, 25));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, hold.name(), hold, use.name(), use,
                release.name(), release), layout, 1.0F, 1.0F);
        NeutralEnvironment looking = new NeutralEnvironment()
                .query("ysm.head_pitch", -25).query("ysm.head_yaw", 40);
        int head = layout.entryForBoneName("Head").auxiliaryIndex();
        Matrix4f expectedDraw = new Matrix4f().rotateZ((float) Math.toRadians(15))
                .rotateY((float) Math.toRadians(-20))
                .rotateX((float) Math.toRadians(-55));
        Matrix4f expectedRelease = new Matrix4f().rotateZ((float) Math.toRadians(25))
                .rotateY((float) Math.toRadians(50))
                .rotateX((float) Math.toRadians(-30));

        ParallelAnimationProgram.Frame transition = program.sampleAutomaticWithEndingAt(
                0, List.of(release.name()), use.name(), 0, 1, looking);
        assertMatrix(expectedDraw, transition.wholeModelDeltas()[head]);
        transition = program.sampleAutomaticWithEndingAt(
                0, List.of(release.name()), use.name(), 0, 0.5F, looking);
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(20))
                        .rotateY((float) Math.toRadians(15))
                        .rotateX((float) Math.toRadians(-42.5)),
                transition.wholeModelDeltas()[head]);
        transition = program.sampleAutomaticWithEndingAt(
                0, List.of(release.name()), use.name(), 0, 0, looking);
        assertMatrix(expectedRelease, transition.wholeModelDeltas()[head]);

        ParallelAnimationProgram.Frame ending = program.sampleAutomaticOwnershipEndingAt(
                0, List.of(release.name()), 0, List.of(hold.name()), release.name(), 0.5F,
                looking, new NeutralEnvironment()
                        .query("ysm.head_pitch", 50).query("ysm.head_yaw", -60));
        assertFalse(ending.replaceEpicFightPose());
        assertFalse(ending.customFullBodyPose());
        assertEquals(0.5F, ending.fullBodyBlendWeight(), 0.00001F);
        assertMatrix(expectedRelease, ending.fullBodyBlendSource()[head]);
        assertIdentity(ending.wholeModelDeltas()[head]);
    }

    @Test
    void blendsTheLastDrawPoseIntoTheCustomBowReleasePose() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_bow", hidden);
        AnimationClip hold = customBowHold();

        AnimationClip use = new AnimationClip("use_mainhand:bow");
        use.boneTracks().put("RightArm", rotation(0.0D, 80.0D, 0.0D));
        use.boneTracks().put("custom_bow", rotation(0.0D, 25.0D, 0.0D));
        use.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));

        AnimationClip release = new AnimationClip("swing:bow");
        release.boneTracks().put("RightArm", rotation(0.0D, -20.0D, 0.0D));
        release.boneTracks().put("custom_bow", rotation(0.0D, -15.0D, 0.0D));
        release.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));

        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, hold.name(), hold, use.name(), use,
                release.name(), release), layout, 1.0F, 1.0F);
        int rightArm = layout.entryForBoneName("RightArm").auxiliaryIndex();

        OpenMatrix4f drawn = new OpenMatrix4f().load(program.sampleAutomaticAt(
                0.0D, List.of(use.name()), new NeutralEnvironment())
                .wholeModelDeltas()[rightArm]);
        OpenMatrix4f released = new OpenMatrix4f().load(program.sampleAutomaticAt(
                0.0D, List.of(release.name()), new NeutralEnvironment())
                .wholeModelDeltas()[rightArm]);
        OpenMatrix4f transitionStart = new OpenMatrix4f().load(
                program.sampleAutomaticWithEndingAt(
                        0.0D, List.of(release.name()), use.name(),
                        0.0D, 1.0F, new NeutralEnvironment())
                        .wholeModelDeltas()[rightArm]);
        OpenMatrix4f transitionMiddle = new OpenMatrix4f().load(
                program.sampleAutomaticWithEndingAt(
                        0.0D, List.of(release.name()), use.name(),
                        0.0D, 0.5F, new NeutralEnvironment())
                        .wholeModelDeltas()[rightArm]);

        assertMatrixEquals(drawn, transitionStart);
        assertFalse(matrixEquals(transitionMiddle, drawn));
        assertFalse(matrixEquals(transitionMiddle, released));
    }

    @Test
    void customBowEndingUsesTheSavedEvaluatedPoseInsteadOfCurrentMolangValues() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_bow", hidden);
        AnimationClip hold = customBowHold();
        AnimationClip use = new AnimationClip("use_mainhand:bow");
        AnimationClip.BoneTracks drawArm = new AnimationClip.BoneTracks();
        drawArm.rotation(expressionTrack("0", "v.draw_angle", "0"));
        use.boneTracks().put("RightArm", drawArm);
        use.boneTracks().put("custom_bow", rotation(0.0D, 25.0D, 0.0D));
        use.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));
        AnimationClip release = new AnimationClip("swing:bow");
        release.boneTracks().put("RightArm", rotation(0.0D, -20.0D, 0.0D));
        release.boneTracks().put("custom_bow", rotation(0.0D, -15.0D, 0.0D));
        release.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, hold.name(), hold, use.name(), use,
                release.name(), release), layout, 1.0F, 1.0F);
        NeutralEnvironment drawnEnvironment = new NeutralEnvironment();
        drawnEnvironment.writeVariable(
                ExpressionEngine.slot("v.draw_angle"), 80.0D);
        NeutralEnvironment releasedEnvironment = new NeutralEnvironment();
        releasedEnvironment.writeVariable(
                ExpressionEngine.slot("v.draw_angle"), -70.0D);
        int rightArm = layout.entryForBoneName("RightArm").auxiliaryIndex();

        OpenMatrix4f drawn = new OpenMatrix4f().load(program.sampleAutomaticAt(
                0.0D, List.of(use.name()), drawnEnvironment)
                .wholeModelDeltas()[rightArm]);
        OpenMatrix4f transitionStart = new OpenMatrix4f().load(
                program.sampleAutomaticWithEndingAt(
                        0.0D, List.of(release.name()), use.name(),
                        0.0D, 1.0F, drawnEnvironment, releasedEnvironment)
                        .wholeModelDeltas()[rightArm]);
        OpenMatrix4f reevaluatedWithReleaseValues = new OpenMatrix4f().load(
                program.sampleAutomaticAt(
                        0.0D, List.of(use.name()), releasedEnvironment)
                        .wholeModelDeltas()[rightArm]);

        assertMatrixEquals(drawn, transitionStart);
        assertFalse(matrixEquals(transitionStart, reevaluatedWithReleaseValues));
    }

    @Test
    void blendsTheSavedCustomBowSwingPoseIntoTheResumedHoldLayer() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_bow", hidden);
        AnimationClip hold = new AnimationClip("hold_mainhand:bow");
        hold.boneTracks().put("RightArm", rotation(0.0D, 10.0D, 0.0D));
        hold.boneTracks().put("custom_bow", rotation(0.0D, 5.0D, 0.0D));
        hold.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));
        AnimationClip release = new AnimationClip("swing:bow");
        release.boneTracks().put("RightArm", rotation(0.0D, -50.0D, 0.0D));
        release.boneTracks().put("custom_bow", rotation(0.0D, -15.0D, 0.0D));
        release.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, hold.name(), hold,
                release.name(), release), layout, 1.0F, 1.0F);
        int rightArm = layout.entryForBoneName("RightArm").auxiliaryIndex();

        OpenMatrix4f released = new OpenMatrix4f().load(program.sampleAutomaticAt(
                0.0D, List.of(release.name()), new NeutralEnvironment())
                .wholeModelDeltas()[rightArm]);
        OpenMatrix4f resumedHold = new OpenMatrix4f().load(
                program.sampleAutomaticWithEndingAt(
                        0.0D, List.of(hold.name()), release.name(),
                        0.0D, 0.0F, new NeutralEnvironment())
                        .wholeModelDeltas()[rightArm]);
        OpenMatrix4f transitionStart = new OpenMatrix4f().load(
                program.sampleAutomaticWithEndingAt(
                        0.0D, List.of(hold.name()), release.name(),
                        0.0D, 1.0F, new NeutralEnvironment())
                        .wholeModelDeltas()[rightArm]);
        OpenMatrix4f transitionMiddle = new OpenMatrix4f().load(
                program.sampleAutomaticWithEndingAt(
                        0.0D, List.of(hold.name()), release.name(),
                        0.0D, 0.5F, new NeutralEnvironment())
                        .wholeModelDeltas()[rightArm]);

        assertMatrixEquals(released, transitionStart);
        assertFalse(matrixEquals(transitionMiddle, released));
        assertFalse(matrixEquals(transitionMiddle, resumedHold));
    }

    @Test
    void finalBowEndingPublishesSavedFullBodySourceOverTheLiveNormalTarget() {
        GeometryDocument geometry = bowUpperBodyGeometry();
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_bow", hidden);
        AnimationClip hold = new AnimationClip("hold_mainhand:bow");
        hold.boneTracks().put("custom_bow", rotation(0.0D, 5.0D, 0.0D));
        hold.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));
        AnimationClip release = new AnimationClip("swing:bow");
        AnimationClip.BoneTracks releaseArm = new AnimationClip.BoneTracks();
        releaseArm.rotation(expressionTrack("0", "v.release_angle", "0"));
        release.boneTracks().put("RightArm", releaseArm);
        release.boneTracks().put("custom_bow", rotation(0.0D, -15.0D, 0.0D));
        release.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(pre.name(), pre, hold.name(), hold,
                release.name(), release), layout, 1.0F, 1.0F);
        NeutralEnvironment releasedEnvironment = new NeutralEnvironment();
        releasedEnvironment.writeVariable(
                ExpressionEngine.slot("v.release_angle"), -55.0D);
        NeutralEnvironment normalEnvironment = new NeutralEnvironment();
        normalEnvironment.writeVariable(
                ExpressionEngine.slot("v.release_angle"), 75.0D);
        int rightArm = layout.entryForBoneName("RightArm").auxiliaryIndex();
        int prop = layout.entryForBoneName("custom_bow").auxiliaryIndex();
        OpenMatrix4f expectedSource = new OpenMatrix4f().load(
                program.sampleAutomaticAt(0.0D, List.of(release.name()),
                        releasedEnvironment).wholeModelDeltas()[rightArm]);

        ParallelAnimationProgram.Frame ending =
                program.sampleAutomaticOwnershipEndingAt(
                        0.0D, List.of(release.name()),
                        0.0D, List.of(hold.name()), release.name(), 0.5F,
                        releasedEnvironment, normalEnvironment);

        assertFalse(ending.replaceEpicFightPose(),
                "the final ending target must remain the ordinary Epic-owned path");
        assertEquals(0.5F, ending.fullBodyBlendWeight(), 0.00001F);
        assertTrue(ending.fullBodyBlendSource() != null);
        assertMatrixEquals(expectedSource, ending.fullBodyBlendSource()[rightArm]);
        assertEquals(HumanoidRig.RIGHT_TOOL, ending.heldItemAnchorJoints()[prop]);
        assertTrue(ending.replaceEpicFightAnchors()[prop]);
        assertFalse(ending.replaceEpicFightAnchors()[rightArm]);
    }

    @Test
    void restartsSwingChannelForAChangedOrRewoundEpicFightAttack() {
        AutomaticAnimationSelector.State state = new AutomaticAnimationSelector.State();
        AnimationConditionMatcher.SwingSignal first =
                new AnimationConditionMatcher.SwingSignal(
                        true, "epicfight:sword/attack1", 0.1F);
        String firstToken = state.swingToken(InteractionHand.MAIN_HAND, first);

        assertEquals(firstToken, state.swingToken(InteractionHand.MAIN_HAND,
                new AnimationConditionMatcher.SwingSignal(
                        true, "epicfight:sword/attack1", 0.5F)));
        assertFalse(firstToken.equals(state.swingToken(InteractionHand.MAIN_HAND,
                new AnimationConditionMatcher.SwingSignal(
                        true, "epicfight:sword/attack1", 0.05F))));
        String changed = state.swingToken(InteractionHand.MAIN_HAND,
                new AnimationConditionMatcher.SwingSignal(
                        true, "epicfight:sword/attack2", 0.0F));
        assertFalse(firstToken.equals(changed));
        state.swingToken(InteractionHand.MAIN_HAND,
                new AnimationConditionMatcher.SwingSignal(false, "", 0.0F));
        assertFalse(changed.equals(state.swingToken(InteractionHand.MAIN_HAND,
                first)));
    }

    @Test
    void neverRetainsAutomaticAnimationsAsRouletteClips() {
        GeometryDocument geometry = headAndEar();
        AnimationClip condition = new AnimationClip("vehicle$minecraft:pig");
        condition.boneTracks().put("ear", rotation(0.0D, 0.0D, 90.0D));
        ParallelAnimationProgram program = program(geometry, condition);

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                0.0D, condition.name(), 0.0D, new NeutralEnvironment());

        assertIdentity(frame.wholeModelDeltas()[0]);
        assertIdentity(frame.wholeModelDeltas()[1]);
    }

    @Test
    void ignoresMajorPoseTracksEvenForTheirAuxiliaryChildren() {
        GeometryDocument geometry = headAndEar();
        AnimationClip clip = new AnimationClip("parallel0");
        clip.boneTracks().put("head", rotation(0.0D, 0.0D, 90.0D));
        ParallelAnimationProgram program = program(geometry, clip);

        ParallelAnimationProgram.Frame frame = program.sampleAt(0.0D, new NeutralEnvironment());

        assertIdentity(frame.parallelDeltas()[0]);
        assertIdentity(frame.parallelDeltas()[1]);
    }

    @Test
    void appliesPoseTracksOnlyToTheAddressedAuxiliaryBone() {
        GeometryDocument geometry = headAndEar();
        AnimationClip clip = new AnimationClip("parallel0");
        clip.boneTracks().put("ear", rotation(0.0D, 0.0D, 90.0D));
        ParallelAnimationProgram program = program(geometry, clip);

        ParallelAnimationProgram.Frame frame = program.sampleAt(0.0D, new NeutralEnvironment());

        assertFalse(isIdentity(frame.parallelDeltas()[1]));
    }

    @Test
    void composesAnimatedLocalTransformAfterTheRotatedParentBindFrame() {
        GeometryDocument geometry = headAndEar();
        GeometryDocument.Bone ear = geometry.bones().get("ear");
        ear.rotation(0.0F, 0.0F, (float) Math.toRadians(30.0D));
        AnimationClip clip = new AnimationClip("parallel0");
        clip.boneTracks().put("ear", rotation(0.0D, 0.0D, 90.0D));
        ParallelAnimationProgram program = program(geometry, clip);

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                0.0D, new NeutralEnvironment());

        Matrix4f bind = new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                .rotateZ((float) Math.toRadians(30.0D)).translate(0.0F, -1.0F, 0.0F);
        Matrix4f animated = new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                .rotateZ((float) Math.toRadians(120.0D)).translate(0.0F, -1.0F, 0.0F);
        assertMatrix(new Matrix4f(animated).mul(new Matrix4f(bind).invert()),
                frame.parallelDeltas()[1]);
    }

    @Test
    void accumulatesRotationFromAllParallelClips() {
        GeometryDocument geometry = headAndEar();
        AnimationClip lowerPriority = new AnimationClip("parallel0");
        lowerPriority.boneTracks().put("ear", rotation(0.0D, 0.0D, 10.0D));
        AnimationClip higherPriority = new AnimationClip("parallel1");
        higherPriority.boneTracks().put("ear", rotation(0.0D, 0.0D, 25.0D));
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(lowerPriority.name(), lowerPriority,
                higherPriority.name(), higherPriority),
                AuxiliaryBoneLayout.create(geometry), 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                0.0D, new NeutralEnvironment());

        Matrix4f animated = new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                .rotateZ((float) Math.toRadians(35.0D)).translate(0.0F, -1.0F, 0.0F);
        assertMatrix(animated, frame.parallelDeltas()[1]);
    }

    @Test
    void appliesBlendWeightToAParallelRotation() {
        GeometryDocument geometry = headAndEar();
        AnimationClip clip = new AnimationClip("pre_parallel2");
        clip.blendWeight().setConstant(2.0D);
        clip.boneTracks().put("ear", rotation(0.0D, 0.0D, 10.0D));
        ParallelAnimationProgram program = program(geometry, clip);

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                0.0D, new NeutralEnvironment());

        Matrix4f animated = new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                .rotateZ((float) Math.toRadians(20.0D)).translate(0.0F, -1.0F, 0.0F);
        assertMatrix(animated, frame.parallelDeltas()[1]);
    }

    @Test
    void eyeDotPositionIsRelativeEvenWhenItsAuthoredPivotIsFarFromTheCube() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone head = new GeometryDocument.Bone("head");
        GeometryDocument.Bone eyeDot = new GeometryDocument.Bone("RightEyeDot");
        eyeDot.parentName("head");
        eyeDot.pivot(5.95F / 16.0F, 15.35F / 16.0F, -3.55F / 16.0F);
        geometry.add(head);
        geometry.add(eyeDot);
        geometry.linkHierarchy();
        AnimationClip clip = new AnimationClip("pre_parallel3");
        AnimationClip.BoneTracks tracks = new AnimationClip.BoneTracks();
        tracks.position(expressionTrack(
                "math.lerp(0,math.sin(q.anim_time*1440),math.exp(-q.anim_time*5))",
                "0", "0"));
        clip.boneTracks().put(eyeDot.name(), tracks);
        ParallelAnimationProgram program = program(geometry, clip);
        double animationTime = 0.3D;

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                animationTime, new NeutralEnvironment(animationTime));

        double offset = Math.sin(Math.toRadians(animationTime * 1440.0D))
                * Math.exp(-animationTime * 5.0D);
        assertMatrix(new Matrix4f().translation((float) (-offset / 16.0D), 0.0F, 0.0F),
                frame.parallelDeltas()[1]);
    }

    @Test
    void evaluatesScriptTracksWithoutGivingTheirPseudoBonesAPose() {
        GeometryDocument geometry = headAndEar();
        AnimationClip script = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks scriptTracks = new AnimationClip.BoneTracks();
        scriptTracks.rotation(expressionTrack("v.ear_angle=15", "0", "0"));
        script.boneTracks().put("molang", scriptTracks);
        AnimationClip pose = new AnimationClip("parallel0");
        AnimationClip.BoneTracks poseTracks = new AnimationClip.BoneTracks();
        poseTracks.rotation(expressionTrack("0", "0", "v.ear_angle"));
        pose.boneTracks().put("ear", poseTracks);
        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry, Map.of(script.name(), script, pose.name(), pose),
                AuxiliaryBoneLayout.create(geometry), 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                0.0D, new NeutralEnvironment());

        Matrix4f animated = new Matrix4f().translation(0.0F, 1.0F, 0.0F)
                .rotateZ((float) Math.toRadians(15.0D)).translate(0.0F, -1.0F, 0.0F);
        assertMatrix(animated, frame.parallelDeltas()[1]);
    }

    @Test
    void firesTimelineTailBeforeHeadWhenALoopWraps() {
        AnimationClip clip = new AnimationClip("parallel4");
        clip.timeline().add(new AnimationClip.TimelineEvent(
                0.0F, List.of("v.order=v.order*10+1")));
        clip.timeline().add(new AnimationClip.TimelineEvent(
                0.0101F, List.of("v.order=v.order*10+2")));
        NeutralEnvironment environment = new NeutralEnvironment();
        Map<String, Float> lastLocalTime = new HashMap<>();
        lastLocalTime.put(clip.name(), 0.009F);

        ParallelAnimationProgram.fireTimeline(
                clip, 0.005F, environment, lastLocalTime);

        assertTrue(Math.abs(environment.value("v.order") - 21.0D) < 0.00001D);
    }

    @Test
    void treatsMajorScaleTracksAsVisibilityWithoutChangingAuxiliaryMatrices() {
        GeometryDocument geometry = headAndEar();
        AnimationClip clip = new AnimationClip("parallel0");
        AnimationClip.BoneTracks tracks = new AnimationClip.BoneTracks();
        tracks.scale(constantTrack(0.0D, 0.0D, 0.0D));
        clip.boneTracks().put("head", tracks);
        ParallelAnimationProgram program = program(geometry, clip);

        ParallelAnimationProgram.Frame frame = program.sampleAt(0.0D, new NeutralEnvironment());

        assertTrue(frame.hiddenBones().contains("head"));
        assertTrue(frame.hiddenBones().contains("ear"));
        assertIdentity(frame.parallelDeltas()[0]);
    }

    private static ParallelAnimationProgram program(GeometryDocument geometry,
                                                     AnimationClip clip) {
        return new ParallelAnimationProgram(geometry, Map.of(clip.name(), clip),
                AuxiliaryBoneLayout.create(geometry), 1.0F, 1.0F);
    }

    private static AnimationController constantController(
            String controllerName, AnimationClip clip) {
        AnimationController.State state = new AnimationController.State(
                "default", List.of(new AnimationController.AnimationReference(
                clip.name(), "1")), List.of(), List.of(), List.of(),
                new AnimationController.BlendTransition(0.0F, List.of()), false);
        return new AnimationController(controllerName, "default",
                Map.of("default", state));
    }

    private static GeometryDocument headAndEar() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone head = new GeometryDocument.Bone("head");
        GeometryDocument.Bone ear = new GeometryDocument.Bone("ear");
        ear.parentName("head");
        ear.pivot(0.0F, 1.0F, 0.0F);
        geometry.add(head);
        geometry.add(ear);
        geometry.linkHierarchy();
        return geometry;
    }

    private static GeometryDocument officialHeadAndEar() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone head = new GeometryDocument.Bone("Head");
        GeometryDocument.Bone ear = new GeometryDocument.Bone("ear");
        ear.parentName("Head");
        ear.pivot(0.0F, 1.0F, 0.0F);
        geometry.add(head);
        geometry.add(ear);
        geometry.linkHierarchy();
        return geometry;
    }

    private static GeometryDocument equipmentMaskGeometry() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone root = new GeometryDocument.Bone("Root");
        GeometryDocument.Bone leg = new GeometryDocument.Bone("RightLeg");
        GeometryDocument.Bone mask = new GeometryDocument.Bone("Mask");
        leg.parentName("Root");
        mask.parentName("Root");
        geometry.add(root);
        geometry.add(leg);
        geometry.add(mask);
        geometry.linkHierarchy();
        return geometry;
    }

    private static GeometryDocument wrappedRootAndTail() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone wrapper = new GeometryDocument.Bone("MRoot");
        GeometryDocument.Bone root = new GeometryDocument.Bone("Root");
        GeometryDocument.Bone headWrapper = new GeometryDocument.Bone("MHead");
        GeometryDocument.Bone head = new GeometryDocument.Bone("Head");
        GeometryDocument.Bone tail = new GeometryDocument.Bone("tail");
        root.parentName("MRoot");
        headWrapper.parentName("Root");
        head.parentName("MHead");
        tail.parentName("MHead");
        geometry.add(wrapper);
        geometry.add(root);
        geometry.add(headWrapper);
        geometry.add(head);
        geometry.add(tail);
        geometry.linkHierarchy();
        return geometry;
    }

    private static GeometryDocument officialCrawlHeadHierarchy() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone modelRoot = new GeometryDocument.Bone("MRoot");
        GeometryDocument.Bone root = new GeometryDocument.Bone("Root");
        GeometryDocument.Bone allBody = new GeometryDocument.Bone("AllBody");
        GeometryDocument.Bone upBody = new GeometryDocument.Bone("UpBody");
        GeometryDocument.Bone upperBody = new GeometryDocument.Bone("UpperBody");
        GeometryDocument.Bone allHead = new GeometryDocument.Bone("AllHead");
        GeometryDocument.Bone headWrapper = new GeometryDocument.Bone("MHead");
        GeometryDocument.Bone head = new GeometryDocument.Bone("Head");
        GeometryDocument.Bone face = new GeometryDocument.Bone("face");
        root.parentName("MRoot");
        allBody.parentName("Root");
        upBody.parentName("AllBody");
        upperBody.parentName("UpBody");
        allHead.parentName("UpperBody");
        headWrapper.parentName("AllHead");
        head.parentName("MHead");
        face.parentName("Head");
        for (GeometryDocument.Bone bone : List.of(modelRoot, root, allBody,
                upBody, upperBody, allHead, headWrapper, head, face)) {
            geometry.add(bone);
        }
        geometry.linkHierarchy();
        return geometry;
    }

    private static GeometryDocument heldAndBackProps() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone root = new GeometryDocument.Bone("Root");
        GeometryDocument.Bone held = new GeometryDocument.Bone("held_staff");
        GeometryDocument.Bone back = new GeometryDocument.Bone("back_staff");
        held.parentName("Root");
        back.parentName("Root");
        geometry.add(root);
        geometry.add(held);
        geometry.add(back);
        geometry.linkHierarchy();
        return geometry;
    }

    private static GeometryDocument handPropGeometry() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone root = new GeometryDocument.Bone("Root");
        GeometryDocument.Bone arm = new GeometryDocument.Bone("RightArm");
        GeometryDocument.Bone forearm = new GeometryDocument.Bone("RightForeArm");
        GeometryDocument.Bone hand = new GeometryDocument.Bone("RightHand");
        GeometryDocument.Bone grip = new GeometryDocument.Bone("grip");
        GeometryDocument.Bone prop = new GeometryDocument.Bone("custom_prop");
        arm.parentName("Root");
        forearm.parentName("RightArm");
        hand.parentName("RightForeArm");
        grip.parentName("RightHand");
        prop.parentName("grip");
        prop.pivot(0.0F, 1.0F, 0.0F);
        prop.faces().add(new GeometryDocument.Face(new Vector3f[]{
                new Vector3f(-0.5F, 0.0F, 0.0F),
                new Vector3f(0.5F, 0.0F, 0.0F),
                new Vector3f(0.5F, 2.0F, 0.0F),
                new Vector3f(-0.5F, 2.0F, 0.0F)},
                new float[][]{{0.0F, 0.0F}, {1.0F, 0.0F},
                        {1.0F, 1.0F}, {0.0F, 1.0F}},
                new Vector3f(0.0F, 0.0F, 1.0F)));
        geometry.add(root);
        geometry.add(arm);
        geometry.add(forearm);
        geometry.add(hand);
        geometry.add(grip);
        geometry.add(prop);
        geometry.linkHierarchy();
        return geometry;
    }

    private static GeometryDocument bowUpperBodyGeometry() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone root = new GeometryDocument.Bone("Root");
        GeometryDocument.Bone body = new GeometryDocument.Bone("AllBody");
        GeometryDocument.Bone upper = new GeometryDocument.Bone("UpBody");
        GeometryDocument.Bone head = new GeometryDocument.Bone("Head");
        GeometryDocument.Bone rightArm = new GeometryDocument.Bone("RightArm");
        GeometryDocument.Bone rightForearm = new GeometryDocument.Bone("RightForeArm");
        GeometryDocument.Bone rightHand = new GeometryDocument.Bone("RightHand");
        GeometryDocument.Bone rightLocator = new GeometryDocument.Bone("RightHandLocator");
        GeometryDocument.Bone prop = new GeometryDocument.Bone("custom_bow");
        GeometryDocument.Bone circle = new GeometryDocument.Bone("magic_circle");
        GeometryDocument.Bone leftArm = new GeometryDocument.Bone("LeftArm");
        GeometryDocument.Bone leftForearm = new GeometryDocument.Bone("LeftForeArm");
        GeometryDocument.Bone leftHand = new GeometryDocument.Bone("LeftHand");
        GeometryDocument.Bone leftLocator = new GeometryDocument.Bone("LeftHandLocator");
        GeometryDocument.Bone downBody = new GeometryDocument.Bone("DownBody");
        GeometryDocument.Bone rightLeg = new GeometryDocument.Bone("RightLeg");
        body.parentName("Root");
        upper.parentName("AllBody");
        head.parentName("UpBody");
        rightArm.parentName("UpBody");
        rightForearm.parentName("RightArm");
        rightHand.parentName("RightForeArm");
        rightLocator.parentName("RightHand");
        rightLocator.pivot(-3.0F, 0.0F, 0.0F);
        prop.parentName("RightHand");
        circle.parentName("custom_bow");
        leftArm.parentName("UpBody");
        leftForearm.parentName("LeftArm");
        leftHand.parentName("LeftForeArm");
        leftLocator.parentName("LeftHand");
        leftLocator.pivot(3.0F, 0.0F, 0.0F);
        downBody.parentName("AllBody");
        rightLeg.parentName("DownBody");
        prop.faces().add(new GeometryDocument.Face(new Vector3f[]{
                new Vector3f(-0.5F, 0.0F, 0.0F),
                new Vector3f(0.5F, 0.0F, 0.0F),
                new Vector3f(0.5F, 2.0F, 0.0F),
                new Vector3f(-0.5F, 2.0F, 0.0F)},
                new float[][]{{0.0F, 0.0F}, {1.0F, 0.0F},
                        {1.0F, 1.0F}, {0.0F, 1.0F}},
                new Vector3f(0.0F, 0.0F, 1.0F)));
        for (GeometryDocument.Bone bone : List.of(root, body, upper, head,
                rightArm, rightForearm, rightHand, prop,
                rightLocator, circle, leftArm, leftForearm, leftHand, leftLocator,
                downBody, rightLeg)) {
            geometry.add(bone);
        }
        geometry.linkHierarchy();
        return geometry;
    }

    private static AnimationClip customSwordHold(double armRotation) {
        AnimationClip hold = new AnimationClip("hold_mainhand:sword");
        hold.boneTracks().put("RightArm", rotation(0.0D, 0.0D, armRotation));
        hold.boneTracks().put("grip", rotation(0.0D, 0.0D, 0.0D));
        hold.boneTracks().put("custom_prop", rotation(0.0D, 0.0D, 35.0D));
        AnimationClip.BoneTracks visible = hold.boneTracks().get("custom_prop");
        visible.scale(constantTrack(1.0D, 1.0D, 1.0D));
        return hold;
    }

    private static AnimationClip hiddenCustomBow() {
        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hidden = new AnimationClip.BoneTracks();
        hidden.scale(constantTrack(0, 0, 0));
        pre.boneTracks().put("custom_bow", hidden);
        return pre;
    }

    private static AnimationClip customBowHold() {
        AnimationClip hold = new AnimationClip("hold_mainhand:bow");
        hold.boneTracks().put("custom_bow", rotation(0.0D, 0.0D, 0.0D));
        hold.boneTracks().get("custom_bow")
                .scale(constantTrack(1.0D, 1.0D, 1.0D));
        return hold;
    }

    private static AnimationClip.BoneTracks rotation(double x, double y, double z) {
        AnimationClip.BoneTracks tracks = new AnimationClip.BoneTracks();
        tracks.rotation(constantTrack(x, y, z));
        return tracks;
    }

    private static AnimationClip.BoneTracks rotationExpression(
            String x, String y, String z) {
        AnimationClip.BoneTracks tracks = new AnimationClip.BoneTracks();
        tracks.rotation(expressionTrack(x, y, z));
        return tracks;
    }

    private static AnimationClip.Track constantTrack(double x, double y, double z) {
        AnimationClip.VectorValue value = new AnimationClip.VectorValue();
        value.setConstant(0, x);
        value.setConstant(1, y);
        value.setConstant(2, z);
        AnimationClip.Track track = new AnimationClip.Track();
        track.keyframes().add(new AnimationClip.Keyframe(0.0F,
                AnimationClip.Interpolation.LINEAR, value, null));
        return track;
    }

    private static AnimationClip.Track linearTrack(
            float endTime, double startX, double startY, double startZ,
            double endX, double endY, double endZ) {
        AnimationClip.VectorValue start = new AnimationClip.VectorValue();
        start.setConstant(0, startX);
        start.setConstant(1, startY);
        start.setConstant(2, startZ);
        AnimationClip.VectorValue end = new AnimationClip.VectorValue();
        end.setConstant(0, endX);
        end.setConstant(1, endY);
        end.setConstant(2, endZ);
        AnimationClip.Track track = new AnimationClip.Track();
        track.keyframes().add(new AnimationClip.Keyframe(0.0F,
                AnimationClip.Interpolation.LINEAR, start, null));
        track.keyframes().add(new AnimationClip.Keyframe(endTime,
                AnimationClip.Interpolation.LINEAR, end, null));
        return track;
    }

    private static AnimationClip.Track expressionTrack(String x, String y, String z) {
        AnimationClip.VectorValue value = new AnimationClip.VectorValue();
        value.setExpression(0, x);
        value.setExpression(1, y);
        value.setExpression(2, z);
        AnimationClip.Track track = new AnimationClip.Track();
        track.keyframes().add(new AnimationClip.Keyframe(0.0F,
                AnimationClip.Interpolation.LINEAR, value, null));
        return track;
    }

    private static void assertIdentity(OpenMatrix4f matrix) {
        assertTrue(isIdentity(matrix));
    }

    private static void assertMatrix(Matrix4f expected, OpenMatrix4f actual) {
        float epsilon = 0.00001F;
        assertTrue(Math.abs(expected.m00() - actual.m00) < epsilon
                && Math.abs(expected.m01() - actual.m01) < epsilon
                && Math.abs(expected.m02() - actual.m02) < epsilon
                && Math.abs(expected.m03() - actual.m03) < epsilon
                && Math.abs(expected.m10() - actual.m10) < epsilon
                && Math.abs(expected.m11() - actual.m11) < epsilon
                && Math.abs(expected.m12() - actual.m12) < epsilon
                && Math.abs(expected.m13() - actual.m13) < epsilon
                && Math.abs(expected.m20() - actual.m20) < epsilon
                && Math.abs(expected.m21() - actual.m21) < epsilon
                && Math.abs(expected.m22() - actual.m22) < epsilon
                && Math.abs(expected.m23() - actual.m23) < epsilon
                && Math.abs(expected.m30() - actual.m30) < epsilon
                && Math.abs(expected.m31() - actual.m31) < epsilon
                && Math.abs(expected.m32() - actual.m32) < epsilon
                && Math.abs(expected.m33() - actual.m33) < epsilon);

        Vector4f expectedPoint = expected.transform(
                new Vector4f(2.25F, -3.5F, 4.75F, 1.0F));
        Vec4f actualPoint = OpenMatrix4f.transform(actual,
                new Vec4f(2.25F, -3.5F, 4.75F, 1.0F), new Vec4f());
        assertTrue(Math.abs(expectedPoint.x - actualPoint.x) < epsilon
                && Math.abs(expectedPoint.y - actualPoint.y) < epsilon
                && Math.abs(expectedPoint.z - actualPoint.z) < epsilon
                && Math.abs(expectedPoint.w - actualPoint.w) < epsilon);
    }

    private static void assertMatrixEquals(OpenMatrix4f expected, OpenMatrix4f actual) {
        assertTrue(matrixEquals(expected, actual));
    }

    private static boolean matrixEquals(OpenMatrix4f expected, OpenMatrix4f actual) {
        float epsilon = 0.00001F;
        return Math.abs(expected.m00 - actual.m00) < epsilon
                && Math.abs(expected.m01 - actual.m01) < epsilon
                && Math.abs(expected.m02 - actual.m02) < epsilon
                && Math.abs(expected.m03 - actual.m03) < epsilon
                && Math.abs(expected.m10 - actual.m10) < epsilon
                && Math.abs(expected.m11 - actual.m11) < epsilon
                && Math.abs(expected.m12 - actual.m12) < epsilon
                && Math.abs(expected.m13 - actual.m13) < epsilon
                && Math.abs(expected.m20 - actual.m20) < epsilon
                && Math.abs(expected.m21 - actual.m21) < epsilon
                && Math.abs(expected.m22 - actual.m22) < epsilon
                && Math.abs(expected.m23 - actual.m23) < epsilon
                && Math.abs(expected.m30 - actual.m30) < epsilon
                && Math.abs(expected.m31 - actual.m31) < epsilon
                && Math.abs(expected.m32 - actual.m32) < epsilon
                && Math.abs(expected.m33 - actual.m33) < epsilon;
    }

    private static boolean isIdentity(OpenMatrix4f matrix) {
        return Math.abs(matrix.m00 - 1.0F) < 0.00001F
                && Math.abs(matrix.m11 - 1.0F) < 0.00001F
                && Math.abs(matrix.m22 - 1.0F) < 0.00001F
                && Math.abs(matrix.m33 - 1.0F) < 0.00001F
                && Math.abs(matrix.m01) < 0.00001F && Math.abs(matrix.m02) < 0.00001F
                && Math.abs(matrix.m03) < 0.00001F && Math.abs(matrix.m10) < 0.00001F
                && Math.abs(matrix.m12) < 0.00001F && Math.abs(matrix.m13) < 0.00001F
                && Math.abs(matrix.m20) < 0.00001F && Math.abs(matrix.m21) < 0.00001F
                && Math.abs(matrix.m23) < 0.00001F && Math.abs(matrix.m30) < 0.00001F
                && Math.abs(matrix.m31) < 0.00001F && Math.abs(matrix.m32) < 0.00001F;
    }

    private static GeometryDocument fullBodyHumanoidPropAndTailRig() {
        GeometryDocument geometry = new GeometryDocument();
        GeometryDocument.Bone root = new GeometryDocument.Bone("Root");
        GeometryDocument.Bone body = new GeometryDocument.Bone("AllBody");
        GeometryDocument.Bone upper = new GeometryDocument.Bone("UpBody");
        GeometryDocument.Bone head = new GeometryDocument.Bone("Head");
        GeometryDocument.Bone rightArm = new GeometryDocument.Bone("RightArm");
        GeometryDocument.Bone rightForearm = new GeometryDocument.Bone("RightForeArm");
        GeometryDocument.Bone rightHand = new GeometryDocument.Bone("RightHand");
        GeometryDocument.Bone grip = new GeometryDocument.Bone("grip");
        GeometryDocument.Bone prop = new GeometryDocument.Bone("custom_prop");
        GeometryDocument.Bone leftArm = new GeometryDocument.Bone("LeftArm");
        GeometryDocument.Bone downBody = new GeometryDocument.Bone("DownBody");
        GeometryDocument.Bone rightLeg = new GeometryDocument.Bone("RightLeg");
        GeometryDocument.Bone tail = new GeometryDocument.Bone("tail");
        body.parentName("Root");
        upper.parentName("AllBody");
        head.parentName("UpBody");
        rightArm.parentName("UpBody");
        rightForearm.parentName("RightArm");
        rightHand.parentName("RightForeArm");
        grip.parentName("RightHand");
        prop.parentName("grip");
        leftArm.parentName("UpBody");
        downBody.parentName("AllBody");
        rightLeg.parentName("DownBody");
        tail.parentName("AllBody");
        prop.faces().add(new GeometryDocument.Face(new Vector3f[]{
                new Vector3f(-0.5F, 0.0F, 0.0F),
                new Vector3f(0.5F, 0.0F, 0.0F),
                new Vector3f(0.5F, 2.0F, 0.0F),
                new Vector3f(-0.5F, 2.0F, 0.0F)},
                new float[][]{{0.0F, 0.0F}, {1.0F, 0.0F},
                        {1.0F, 1.0F}, {0.0F, 1.0F}},
                new Vector3f(0.0F, 0.0F, 1.0F)));
        for (GeometryDocument.Bone bone : List.of(root, body, upper, head,
                rightArm, rightForearm, rightHand, grip, prop,
                leftArm, downBody, rightLeg, tail)) {
            geometry.add(bone);
        }
        geometry.linkHierarchy();
        return geometry;
    }

    @Test
    void roulettePoseUnifiesPreParallelPropsMainBaseOverridesTailAndYieldsToEpicFightAction() {
        GeometryDocument geometry = fullBodyHumanoidPropAndTailRig();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        int rightArmIdx = layout.entryForBoneName("RightArm").auxiliaryIndex();
        int rightLegIdx = layout.entryForBoneName("RightLeg").auxiliaryIndex();
        int propIdx = layout.entryForBoneName("custom_prop").auxiliaryIndex();
        int tailIdx = layout.entryForBoneName("tail").auxiliaryIndex();

        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hiddenProp = new AnimationClip.BoneTracks();
        hiddenProp.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_prop", hiddenProp);
        pre.boneTracks().put("tail", rotation(0.0D, 0.0D, 10.0D));

        AnimationClip idle = new AnimationClip("idle");
        idle.playback(AnimationClip.Playback.REPEAT);
        idle.boneTracks().put("RightLeg", rotation(0.0D, 0.0D, -20.0D));
        idle.boneTracks().put("tail", rotation(0.0D, 0.0D, 25.0D));

        AnimationClip roulette = new AnimationClip("extra0");
        roulette.duration(2.0F);
        roulette.playback(AnimationClip.Playback.REPEAT);
        roulette.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 70.0D));
        roulette.boneTracks().put("tail", rotation(0.0D, 0.0D, 40.0D));
        AnimationClip.BoneTracks visibleProp = new AnimationClip.BoneTracks();
        visibleProp.scale(constantTrack(1.0D, 1.0D, 1.0D));
        roulette.boneTracks().put("custom_prop", visibleProp);

        AnimationClip postParallel = new AnimationClip("parallel0");
        postParallel.boneTracks().put("tail", rotation(0.0D, 0.0D, 5.0D));

        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry,
                Map.of(pre.name(), pre, idle.name(), idle,
                        roulette.name(), roulette, postParallel.name(), postParallel),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame active = program.sampleRouletteAt(
                0.2D, List.of("idle"), "idle", "extra0", 0.2D, false,
                new NeutralEnvironment(), new AnimationControllerProgram.RuntimeState());
        assertTrue(active.replaceEpicFightPose());
        assertNotNull(active.movementPoseKey());
        assertTrue(active.movementPoseKey().startsWith("roulette:extra0:"));
        assertFalse(active.hiddenBones().contains("custom_prop"));
        assertIdentity(active.parallelDeltas()[tailIdx]);
        assertIdentity(active.parallelDeltas()[propIdx]);
        assertFalse(isIdentity(active.wholeModelDeltas()[rightLegIdx]));
        assertFalse(isIdentity(active.wholeModelDeltas()[rightArmIdx]));
        Matrix4f expectedTail = new Matrix4f()
                .rotateZ((float) Math.toRadians(45.0D));
        assertMatrix(expectedTail, active.wholeModelDeltas()[tailIdx]);

        ParallelAnimationProgram.Frame preempted = program.sampleRouletteAt(
                0.2D, List.of("idle"), "idle", "extra0", 0.2D, true,
                new NeutralEnvironment(), new AnimationControllerProgram.RuntimeState());
        assertFalse(preempted.replaceEpicFightPose());
        assertTrue(preempted.hiddenBones().contains("custom_prop"));
        assertIdentity(preempted.wholeModelDeltas()[rightArmIdx]);
        Matrix4f epicIdleTail = new Matrix4f()
                .rotateZ((float) Math.toRadians(30.0D));
        assertMatrix(epicIdleTail, preempted.parallelDeltas()[tailIdx]);
    }

    @Test
    void timelineOnlyRouletteFiresWithoutReplacingEpicFightBodyPose() {
        GeometryDocument geometry = headAndEar();
        AnimationClip voiceOnly = new AnimationClip("extra0");
        voiceOnly.duration(1.0F);
        voiceOnly.timeline().add(new AnimationClip.TimelineEvent(
                0.0F, List.of("v.spoken = 1;")));
        ParallelAnimationProgram program = program(geometry, voiceOnly);
        NeutralEnvironment env = new NeutralEnvironment();

        ParallelAnimationProgram.Frame frame = program.sampleAt(
                0.0D, "extra0", 0.1D, env);

        assertFalse(frame.replaceEpicFightPose());
        assertIdentity(frame.wholeModelDeltas()[0]);
    }

    @Test
    void mountedPoseUnifiesPropsHoldWeaponsPassengerAndPostMainAndYieldsDuringHorsebackCombat() {
        GeometryDocument geometry = fullBodyHumanoidPropAndTailRig();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        int downBodyIdx = layout.entryForBoneName("DownBody").auxiliaryIndex();
        int rightArmIdx = layout.entryForBoneName("RightArm").auxiliaryIndex();
        int leftArmIdx = layout.entryForBoneName("LeftArm").auxiliaryIndex();
        int rightLegIdx = layout.entryForBoneName("RightLeg").auxiliaryIndex();
        int propIdx = layout.entryForBoneName("custom_prop").auxiliaryIndex();

        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hiddenProp = new AnimationClip.BoneTracks();
        hiddenProp.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("custom_prop", hiddenProp);

        AnimationClip sit = new AnimationClip("sit");
        sit.playback(AnimationClip.Playback.HOLD_LAST_FRAME);
        sit.duration(1.0F);
        sit.boneTracks().put("RightLeg", rotation(0.0D, 0.0D, 80.0D));

        AnimationClip hold = customSwordHold(30.0D);

        AnimationClip passenger = new AnimationClip("passenger$minecraft:parrot");
        passenger.playback(AnimationClip.Playback.REPEAT);
        passenger.boneTracks().put("LeftArm", rotation(0.0D, 0.0D, -25.0D));

        AnimationClip postMainClip = new AnimationClip("mounted_torso");
        postMainClip.playback(AnimationClip.Playback.REPEAT);
        postMainClip.boneTracks().put("DownBody", rotation(0.0D, 0.0D, 15.0D));
        AnimationController.State postState = new AnimationController.State(
                "default",
                List.of(new AnimationController.AnimationReference("mounted_torso", "1")),
                List.of(), List.of(), List.of(),
                new AnimationController.BlendTransition(0.0F, List.of()), false);
        AnimationController postMain = new AnimationController(
                "player.post_main", "default",
                Map.of("default", postState));

        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry,
                Map.of(pre.name(), pre, sit.name(), sit, hold.name(), hold,
                        passenger.name(), passenger, postMainClip.name(), postMainClip),
                Map.of(postMain.name(), postMain),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame mounted = program.sampleMountedAt(
                0.2D, List.of("sit", hold.name(), passenger.name()), "sit", false,
                new NeutralEnvironment(), new AnimationControllerProgram.RuntimeState());
        assertTrue(mounted.replaceEpicFightPose());
        assertEquals("mounted:sit", mounted.movementPoseKey());
        assertFalse(mounted.hiddenBones().contains("custom_prop"));
        assertFalse(mounted.replaceEpicFightAnchors()[propIdx]);
        assertIdentity(mounted.heldItemDeltas()[propIdx]);
        assertFalse(isIdentity(mounted.wholeModelDeltas()[rightLegIdx]));
        assertFalse(isIdentity(mounted.wholeModelDeltas()[rightArmIdx]));
        assertFalse(isIdentity(mounted.wholeModelDeltas()[leftArmIdx]));
        assertFalse(isIdentity(mounted.wholeModelDeltas()[downBodyIdx]));
        assertFalse(isIdentity(mounted.wholeModelDeltas()[propIdx]));

        ParallelAnimationProgram.Frame horsebackAttack = program.sampleMountedAt(
                0.2D, List.of("sit", hold.name(), passenger.name()), "sit", true,
                new NeutralEnvironment(), new AnimationControllerProgram.RuntimeState());
        assertFalse(horsebackAttack.replaceEpicFightPose());
        assertTrue(horsebackAttack.replaceEpicFightAnchors()[propIdx]);
        assertFalse(isIdentity(horsebackAttack.heldItemDeltas()[propIdx]));
    }

    @Test
    void fullBodyStatesUnifyControllerAuxiliaryScalesAndOfficialSlotsWithoutPromotingGenericHumanoidControllers() {
        assertTrue(ParallelAnimationProgram.keepsHeldItemControllerOutputs(
                false, false, Set.of(InteractionHand.MAIN_HAND),
                Set.of(), false, true));
        assertFalse(ParallelAnimationProgram.keepsHeldItemControllerOutputs(
                false, false, Set.of(InteractionHand.MAIN_HAND),
                Set.of(), false, false));

        GeometryDocument geometry = fullBodyHumanoidPropAndTailRig();
        AuxiliaryBoneLayout layout = AuxiliaryBoneLayout.create(geometry);
        int headIdx = layout.entryForBoneName("Head").auxiliaryIndex();
        int rightArmIdx = layout.entryForBoneName("RightArm").auxiliaryIndex();
        int tailIdx = layout.entryForBoneName("tail").auxiliaryIndex();

        AnimationClip pre = new AnimationClip("pre_parallel0");
        AnimationClip.BoneTracks hiddenTail = new AnimationClip.BoneTracks();
        hiddenTail.scale(constantTrack(0.0D, 0.0D, 0.0D));
        pre.boneTracks().put("tail", hiddenTail);

        AnimationClip sit = new AnimationClip("sit");
        sit.boneTracks().put("RightLeg", rotation(0.0D, 0.0D, 75.0D));

        AnimationClip genericClip = new AnimationClip("generic_state");
        genericClip.boneTracks().put("Head", rotation(0.0D, 0.0D, 50.0D));
        AnimationClip.BoneTracks revealedTail = rotation(0.0D, 0.0D, 20.0D);
        revealedTail.scale(constantTrack(1.0D, 1.0D, 1.0D));
        genericClip.boneTracks().put("tail", revealedTail);

        AnimationClip holdCtrlClip = new AnimationClip("ctrl_hold");
        holdCtrlClip.boneTracks().put("RightArm", rotation(0.0D, 0.0D, 40.0D));

        AnimationController genericCtrl = new AnimationController(
                "player.extra_state", "default",
                Map.of("default", new AnimationController.State(
                        "default",
                        List.of(new AnimationController.AnimationReference("generic_state", "1")),
                        List.of(), List.of(), List.of(),
                        new AnimationController.BlendTransition(0.0F, List.of()), false)));
        AnimationController holdCtrl = new AnimationController(
                "player.hold_mainhand", "default",
                Map.of("default", new AnimationController.State(
                        "default",
                        List.of(new AnimationController.AnimationReference("ctrl_hold", "1")),
                        List.of(), List.of(), List.of(),
                        new AnimationController.BlendTransition(0.0F, List.of()), false)));

        ParallelAnimationProgram program = new ParallelAnimationProgram(
                geometry,
                Map.of(pre.name(), pre, sit.name(), sit,
                        genericClip.name(), genericClip, holdCtrlClip.name(), holdCtrlClip),
                Map.of(genericCtrl.name(), genericCtrl, holdCtrl.name(), holdCtrl),
                layout, 1.0F, 1.0F);

        ParallelAnimationProgram.Frame frame = program.sampleMountedAt(
                0.1D, List.of("sit"), "sit", false,
                new NeutralEnvironment(), new AnimationControllerProgram.RuntimeState());
        assertTrue(frame.replaceEpicFightPose());
        assertFalse(frame.hiddenBones().contains("tail"));
        assertMatrix(new Matrix4f().rotateZ((float) Math.toRadians(20.0D)),
                frame.wholeModelDeltas()[tailIdx]);
        assertIdentity(frame.parallelDeltas()[tailIdx]);
        assertIdentity(frame.wholeModelDeltas()[headIdx]);
        assertFalse(isIdentity(frame.wholeModelDeltas()[rightArmIdx]));
    }

    @Test
    void rouletteMountedAndStationaryItemSwitchApplyCompleteOfficialHeadPostLayer() {
        GeometryDocument unlockedGeo = headAndEar();
        AnimationClip sitUnlocked = new AnimationClip("sit");
        sitUnlocked.boneTracks().put("ear", rotation(0.0D, 0.0D, 15.0D));
        AnimationClip rouletteUnlocked = new AnimationClip("extra0");
        rouletteUnlocked.boneTracks().put("ear", rotation(0.0D, 0.0D, 15.0D));
        AnimationClip idle = new AnimationClip("idle");
        idle.boneTracks().put("ear", rotation(0.0D, 0.0D, 5.0D));
        AnimationClip switchHold = new AnimationClip("hold_mainhand:sword");
        switchHold.boneTracks().put("head", rotation(0.0D, 0.0D, 10.0D));

        ParallelAnimationProgram unlockedProgram = new ParallelAnimationProgram(
                unlockedGeo,
                Map.of(sitUnlocked.name(), sitUnlocked,
                        rouletteUnlocked.name(), rouletteUnlocked,
                        idle.name(), idle, switchHold.name(), switchHold),
                AuxiliaryBoneLayout.create(unlockedGeo), 1.0F, 1.0F);

        NeutralEnvironment f5Camera = new NeutralEnvironment()
                .query("ysm.head_pitch", -25.0D)
                .query("ysm.head_yaw", 135.0D);
        Matrix4f expectedCameraHead = new Matrix4f()
                .rotateY((float) Math.toRadians(135.0D))
                .rotateX((float) Math.toRadians(-25.0D));

        ParallelAnimationProgram.Frame rouletteTrack = unlockedProgram.sampleAt(
                0.0D, "extra0", 0.0D, f5Camera);
        assertMatrix(expectedCameraHead, rouletteTrack.wholeModelDeltas()[0]);

        ParallelAnimationProgram.Frame mountedTrack = unlockedProgram.sampleMountedAt(
                0.0D, List.of("sit"), "sit", false, f5Camera,
                new AnimationControllerProgram.RuntimeState());
        assertMatrix(expectedCameraHead, mountedTrack.wholeModelDeltas()[0]);

        ParallelAnimationProgram.Frame stationarySwitch = unlockedProgram.sampleItemSwitchAt(
                0.0D, List.of("idle", switchHold.name()), "idle", null,
                Set.of(InteractionHand.MAIN_HAND), Set.of(InteractionHand.MAIN_HAND),
                f5Camera, new AnimationControllerProgram.RuntimeState());
        Matrix4f expectedSwitchHead = new Matrix4f()
                .rotateZ((float) Math.toRadians(10.0D))
                .rotateY((float) Math.toRadians(135.0D))
                .rotateX((float) Math.toRadians(-25.0D));
        assertMatrix(expectedSwitchHead, stationarySwitch.wholeModelDeltas()[0]);

        AnimationClip headLockedRoulette = new AnimationClip("extra0");
        headLockedRoulette.boneTracks().put("head",
                rotationExpression("ysm.head_pitch", "ysm.head_yaw", "0"));
        AnimationClip headLockedSit = new AnimationClip("sit");
        headLockedSit.boneTracks().put("head",
                rotationExpression("ysm.head_pitch", "ysm.head_yaw", "0"));
        ParallelAnimationProgram lockedProgram = new ParallelAnimationProgram(
                unlockedGeo,
                Map.of(headLockedRoulette.name(), headLockedRoulette,
                        headLockedSit.name(), headLockedSit),
                AuxiliaryBoneLayout.create(unlockedGeo), 1.0F, 1.0F);

        assertIdentity(lockedProgram.sampleAt(
                0.0D, "extra0", 0.0D, f5Camera).wholeModelDeltas()[0]);
        assertIdentity(lockedProgram.sampleMountedAt(
                0.0D, List.of("sit"), "sit", false, f5Camera,
                new AnimationControllerProgram.RuntimeState()).wholeModelDeltas()[0]);
    }

    private static final class NeutralEnvironment implements ExpressionEngine.Environment {
        private final Map<Integer, Double> variables = new HashMap<>();
        private final Map<Integer, Double> queries = new HashMap<>();
        private final double animationTime;

        private NeutralEnvironment() {
            this(0.0D);
        }

        private NeutralEnvironment(double animationTime) {
            this.animationTime = animationTime;
        }

        @Override
        public double readVariable(int slot) {
            return variables.getOrDefault(slot, 0.0D);
        }

        @Override
        public boolean hasVariable(int slot) {
            return variables.containsKey(slot);
        }

        @Override
        public void writeVariable(int slot, double value) {
            variables.put(slot, value);
        }

        private double value(String name) {
            return variables.getOrDefault(ExpressionEngine.slot(name), 0.0D);
        }

        private NeutralEnvironment query(String name, double value) {
            queries.put(ExpressionEngine.querySlot(name), value);
            return this;
        }

        @Override
        public double readQuery(int slot) {
            return "query.anim_time".equals(ExpressionEngine.slotName(slot))
                    ? animationTime : queries.getOrDefault(slot, 0.0D);
        }

        @Override
        public double invoke(String name, double[] arguments) {
            return switch (name) {
                case "math.sin" -> Math.sin(Math.toRadians(arguments[0]));
                case "math.exp" -> Math.exp(arguments[0]);
                case "math.lerp" -> arguments[0]
                        + (arguments[1] - arguments[0]) * arguments[2];
                default -> 0.0D;
            };
        }

        @Override
        public double invokeWithText(String name, String[] arguments) {
            return 0.0D;
        }
    }
}
