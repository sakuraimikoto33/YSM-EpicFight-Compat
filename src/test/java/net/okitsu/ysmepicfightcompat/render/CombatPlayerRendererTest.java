package net.okitsu.ysmepicfightcompat.render;

import net.minecraft.core.Direction;
import net.okitsu.ysmepicfightcompat.animation.MovementAnimationType;
import org.junit.jupiter.api.Test;
import yesman.epicfight.api.client.model.Meshes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CombatPlayerRendererTest {
    @Test
    void missingConvertedMeshPreservesTheSlimSkinFallback() {
        assertSame(Meshes.ALEX, CombatPlayerRenderer.selectMeshProvider(null, "slim"));
    }

    @Test
    void otherSkinNamesKeepTheOrdinaryBipedFallback() {
        for (String modelName : new String[]{"default", "unknown", "", null}) {
            assertSame(Meshes.BIPED,
                    CombatPlayerRenderer.selectMeshProvider(null, modelName),
                    "Unexpected fallback for skin model " + modelName);
        }
    }

    @Test
    void convertedMeshKeepsPriorityRegardlessOfTheSkinModel() {
        // Compare accessor identity only; resolving meshes would require render resources.
        for (String modelName : new String[]{"slim", "default", "unknown", "", null}) {
            assertSame(Meshes.BIPED_OUTLAYER,
                    CombatPlayerRenderer.selectMeshProvider(Meshes.BIPED_OUTLAYER, modelName));
        }
    }

    @Test
    void eachSelectionFollowsCurrentMeshAvailabilityAndSkinModel() {
        assertSame(Meshes.BIPED, CombatPlayerRenderer.selectMeshProvider(null, "default"));
        assertSame(Meshes.ALEX, CombatPlayerRenderer.selectMeshProvider(null, "slim"));
        assertSame(Meshes.BIPED_OUTLAYER,
                CombatPlayerRenderer.selectMeshProvider(Meshes.BIPED_OUTLAYER, "slim"));
        assertSame(Meshes.ALEX, CombatPlayerRenderer.selectMeshProvider(null, "slim"));
        assertSame(Meshes.BIPED, CombatPlayerRenderer.selectMeshProvider(null, "default"));
    }

    @Test
    void officialCreativeFlightYawUsesWrappedBodyInterpolation() {
        assertEquals(180.0F,
                CombatPlayerRenderer.officialBodyYaw(170.0F, -170.0F, 0.5F),
                0.0001F);
    }

    @Test
    void outerCorrectionReplacesEpicYawWithOfficialBodyYaw() {
        assertEquals(-30.0F,
                CombatPlayerRenderer.outerYawCorrection(20.0F, 50.0F),
                0.0001F);
        assertEquals(20.0F,
                CombatPlayerRenderer.outerYawCorrection(-170.0F, 170.0F),
                0.0001F);
        assertEquals(-2.0F,
                CombatPlayerRenderer.outerYawCorrection(179.0F, -179.0F),
                0.0001F);
        assertEquals(2.0F,
                CombatPlayerRenderer.outerYawCorrection(-179.0F, 179.0F),
                0.0001F);
    }

    @Test
    void outerCorrectionProducesOfficialFinalModelYaw() {
        assertFinalModelYaw(20.0F, 50.0F);
        assertFinalModelYaw(-170.0F, 170.0F);
        assertFinalModelYaw(179.0F, -179.0F);
        assertFinalModelYaw(-179.0F, 179.0F);
    }

    @Test
    void itemSwitchOwnershipUsesOfficialMovementTransformIndependently() {
        assertTrue(CombatPlayerRenderer.shouldUseOfficialMovementTransform(
                MovementAnimationType.CREATIVE_FLIGHT,
                false, true, false, true));
        assertTrue(CombatPlayerRenderer.shouldUseOfficialMovementTransform(
                MovementAnimationType.SWIM,
                true, false, false, true));
        assertTrue(CombatPlayerRenderer.shouldUseOfficialMovementTransform(
                MovementAnimationType.LADDER_DOWN,
                false, true, false, true));
        assertFalse(CombatPlayerRenderer.shouldUseOfficialMovementTransform(
                MovementAnimationType.SWIM,
                false, false, false, true));
        assertFalse(CombatPlayerRenderer.shouldUseOfficialMovementTransform(
                MovementAnimationType.LADDER_UP,
                false, true, true, true));
        assertFalse(CombatPlayerRenderer.shouldUseOfficialMovementTransform(
                MovementAnimationType.CREATIVE_FLIGHT,
                false, true, false, false));
        assertFalse(CombatPlayerRenderer.shouldUseOfficialMovementTransform(
                null, true, true, false, true));
    }

    @Test
    void crawlUsesOfficialBodyYawWithoutChangingSwimOrLadderOrientation() {
        assertTrue(CombatPlayerRenderer.usesOfficialBodyYaw(
                MovementAnimationType.CRAWL_IDLE));
        assertTrue(CombatPlayerRenderer.usesOfficialBodyYaw(
                MovementAnimationType.CRAWL_MOVE));
        assertTrue(CombatPlayerRenderer.usesOfficialBodyYaw(
                MovementAnimationType.CREATIVE_FLIGHT));
        assertFalse(CombatPlayerRenderer.usesOfficialBodyYaw(
                MovementAnimationType.SWIM));
        assertFalse(CombatPlayerRenderer.usesOfficialBodyYaw(
                MovementAnimationType.LADDER_UP));
        assertFalse(CombatPlayerRenderer.usesOfficialBodyYaw(null));
    }

    @Test
    void officialLadderYawFacesTheContactedWall() {
        assertEquals(0.0F,
                CombatPlayerRenderer.officialLadderYaw(Direction.NORTH), 0.0001F);
        assertEquals(180.0F,
                CombatPlayerRenderer.officialLadderYaw(Direction.SOUTH), 0.0001F);
        assertEquals(270.0F,
                CombatPlayerRenderer.officialLadderYaw(Direction.WEST), 0.0001F);
        assertEquals(90.0F,
                CombatPlayerRenderer.officialLadderYaw(Direction.EAST), 0.0001F);
    }

    @Test
    void swimCorrectionCancelsOnlyEpicFightsWaterPitch() {
        assertEquals(0.0F,
                CombatPlayerRenderer.epicSwimPitch(0.0F, 30.0F, true), 0.0001F);
        assertEquals(15.0F,
                CombatPlayerRenderer.epicSwimPitch(0.5F, 30.0F, true), 0.0001F);
        assertEquals(30.0F,
                CombatPlayerRenderer.epicSwimPitch(1.0F, 30.0F, true), 0.0001F);
        assertEquals(0.0F,
                CombatPlayerRenderer.epicSwimPitch(1.0F, 30.0F, false), 0.0001F);
    }

    @Test
    void directFullBodyPosesAlignOuterModelYawExceptDuringEpicFightActions() {
        assertTrue(CombatPlayerRenderer.shouldUseOfficialDirectFullBodyYaw(
                true, false, false, true));
        assertTrue(CombatPlayerRenderer.shouldUseOfficialDirectFullBodyYaw(
                false, true, false, true));
        assertFalse(CombatPlayerRenderer.shouldUseOfficialDirectFullBodyYaw(
                true, true, true, true));
        assertFalse(CombatPlayerRenderer.shouldUseOfficialDirectFullBodyYaw(
                true, false, false, false));
        assertFalse(CombatPlayerRenderer.shouldUseOfficialDirectFullBodyYaw(
                false, false, false, true));
    }

    private static void assertFinalModelYaw(float epicYaw, float officialYaw) {
        float correction = CombatPlayerRenderer.outerYawCorrection(
                epicYaw, officialYaw);
        float actual = wrapDegrees(180.0F - epicYaw + correction);
        float expected = wrapDegrees(180.0F - officialYaw);
        assertEquals(expected, actual, 0.0001F);
    }

    private static float wrapDegrees(float degrees) {
        float wrapped = degrees % 360.0F;
        if (wrapped >= 180.0F) {
            wrapped -= 360.0F;
        }
        if (wrapped < -180.0F) {
            wrapped += 360.0F;
        }
        return wrapped;
    }
}
