package net.okitsu.ysmepicfightcompat.render;

import net.okitsu.ysmepicfightcompat.animation.LiveClientSelection;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerSelectionResolverPolicyTest {
    private record Entry(String modelId, String textureName) {
    }

    @Test
    void initialSightSeedsFromAuthoritativeStateWithoutFlashingUninitializedDefault() {
        Object level = new Object();
        AtomicInteger lookups = new AtomicInteger();
        AtomicReference<Entry> serverTruth = new AtomicReference<>(new Entry("sakura", "pink"));

        // Even if the newly constructed client state briefly reports "default", first sight uses server truth.
        SelectionCachePolicy.State<Entry> first = decide(
                level, 100L, null, LiveClientSelection.selected("default"), serverTruth, lookups);
        assertEquals(new Entry("sakura", "pink"), first.selection());
        assertFalse(first.provisional());
        assertEquals(1, lookups.get());

        // Subsequent frames with the same uninitialized "default" do not trigger a false switch or re-lookup.
        SelectionCachePolicy.State<Entry> second = decide(
                level, 101L, first, LiveClientSelection.selected("default"), serverTruth, lookups);
        assertSame(first, second);
        assertEquals(1, lookups.get());

        // When YSM's own packet arrives and aligns live state to "sakura", zero extra NBT lookups run.
        SelectionCachePolicy.State<Entry> aligned = decide(
                level, 102L, second, LiveClientSelection.selected("sakura"), serverTruth, lookups);
        assertEquals(new Entry("sakura", "pink"), aligned.selection());
        assertFalse(aligned.provisional());
        assertEquals(1, lookups.get());
    }

    @Test
    void liveModelSwitchInvalidatesCacheImmediatelyAndUpgradesTextureOnceServerSyncArrives() {
        Object level = new Object();
        AtomicInteger lookups = new AtomicInteger();
        AtomicReference<Entry> serverTruth = new AtomicReference<>(new Entry("model_a", "red"));

        SelectionCachePolicy.State<Entry> state = decide(
                level, 10L, null, LiveClientSelection.selected("model_a"), serverTruth, lookups);
        assertEquals(new Entry("model_a", "red"), state.selection());
        assertEquals(1, lookups.get());

        // User switches to model_b via GUI or Alt+Y before server tick processes the change.
        SelectionCachePolicy.State<Entry> switched = decide(
                level, 12L, state, LiveClientSelection.selected("model_b"), serverTruth, lookups);
        assertEquals(new Entry("model_b", ""), switched.selection());
        assertTrue(switched.provisional());
        assertEquals(2, lookups.get());

        // Multiple render passes within the same tick (12L) reuse the provisional decision without re-querying.
        SelectionCachePolicy.State<Entry> sameTick = decide(
                level, 12L, switched, LiveClientSelection.selected("model_b"), serverTruth, lookups);
        assertSame(switched, sameTick);
        assertEquals(2, lookups.get());

        // On tick 13L, server sync arrives with model_b's custom texture "azure".
        serverTruth.set(new Entry("model_b", "azure"));
        SelectionCachePolicy.State<Entry> confirmed = decide(
                level, 13L, sameTick, LiveClientSelection.selected("model_b"), serverTruth, lookups);
        assertEquals(new Entry("model_b", "azure"), confirmed.selection());
        assertFalse(confirmed.provisional());
        assertEquals(3, lookups.get());

        // Confirmed entry stays cached for 20 ticks with zero lookups.
        SelectionCachePolicy.State<Entry> cached = decide(
                level, 32L, confirmed, LiveClientSelection.selected("model_b"), serverTruth, lookups);
        assertSame(confirmed, cached);
        assertEquals(3, lookups.get());
    }

    @Test
    void liveDisableSwitchesOffImmediatelyAndReconcilesIfServerRejectsChange() {
        Object level = new Object();
        AtomicInteger lookups = new AtomicInteger();
        AtomicReference<Entry> serverTruth = new AtomicReference<>(new Entry("model_a", "red"));

        SelectionCachePolicy.State<Entry> active = decide(
                level, 50L, null, LiveClientSelection.selected("model_a"), serverTruth, lookups);
        assertEquals(new Entry("model_a", "red"), active.selection());

        // User toggles YSM disabled: immediately returns null before server confirms.
        SelectionCachePolicy.State<Entry> disabled = decide(
                level, 51L, active, LiveClientSelection.disabled(), serverTruth, lookups);
        assertNull(disabled.selection());
        assertTrue(disabled.provisional());

        // If server rejects the change and keeps model_a past PROVISIONAL_MAX_TICKS, client reconciles.
        SelectionCachePolicy.State<Entry> reconciled = decide(
                level, 51L + SelectionCachePolicy.PROVISIONAL_MAX_TICKS,
                disabled, LiveClientSelection.disabled(), serverTruth, lookups);
        assertEquals(new Entry("model_a", "red"), reconciled.selection());
        assertFalse(reconciled.provisional());
    }

    private static SelectionCachePolicy.State<Entry> decide(
            Object level,
            long now,
            SelectionCachePolicy.State<Entry> previous,
            LiveClientSelection live,
            AtomicReference<Entry> serverTruth,
            AtomicInteger lookups) {
        return SelectionCachePolicy.decide(
                level,
                now,
                previous,
                live,
                Entry::modelId,
                modelId -> new Entry(modelId, ""),
                () -> {
                    lookups.incrementAndGet();
                    return serverTruth.get();
                });
    }
}
