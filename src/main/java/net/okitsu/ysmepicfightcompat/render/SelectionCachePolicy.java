package net.okitsu.ysmepicfightcompat.render;

import net.okitsu.ysmepicfightcompat.animation.LiveClientSelection;

import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Pure cache-invalidation policy combining 20-tick authoritative snapshots with instant
 * live client selection transitions.
 */
final class SelectionCachePolicy {
    static final long CACHE_TICKS = 20L;
    static final long PROVISIONAL_MAX_TICKS = 10L;

    record State<S>(
            Object levelToken,
            long readAt,
            S selection,
            LiveClientSelection observedLive,
            boolean provisional,
            long provisionalSince) {
    }

    private SelectionCachePolicy() {
    }

    static <S> State<S> decide(
            Object levelToken,
            long now,
            State<S> previous,
            LiveClientSelection live,
            Function<S, String> modelIdExtractor,
            Function<String, S> provisionalFactory,
            Supplier<S> authoritativeLookup) {
        LiveClientSelection effectiveLive = live == null
                ? LiveClientSelection.unavailable() : live;
        if (previous == null || previous.levelToken() != levelToken || now < previous.readAt()) {
            S auth = authoritativeLookup.get();
            return new State<>(levelToken, now, auth, effectiveLive, false, 0L);
        }

        boolean liveChanged = effectiveLive.status() != LiveClientSelection.Status.UNAVAILABLE
                && !Objects.equals(effectiveLive, previous.observedLive());
        if (liveChanged) {
            return switch (effectiveLive.status()) {
                case SELECTED -> {
                    String nextModel = effectiveLive.modelId();
                    String prevModel = previous.selection() == null
                            ? null : modelIdExtractor.apply(previous.selection());
                    if (!previous.provisional() && Objects.equals(nextModel, prevModel)) {
                        yield new State<>(levelToken, previous.readAt(),
                                previous.selection(), effectiveLive, false, 0L);
                    }
                    S auth = authoritativeLookup.get();
                    if (auth != null && Objects.equals(nextModel, modelIdExtractor.apply(auth))) {
                        yield new State<>(levelToken, now, auth, effectiveLive, false, 0L);
                    }
                    yield new State<>(levelToken, now,
                            provisionalFactory.apply(nextModel), effectiveLive, true, now);
                }
                case DISABLED -> {
                    if (!previous.provisional() && previous.selection() == null) {
                        yield new State<>(levelToken, previous.readAt(),
                                null, effectiveLive, false, 0L);
                    }
                    S auth = authoritativeLookup.get();
                    if (auth == null) {
                        yield new State<>(levelToken, now, null, effectiveLive, false, 0L);
                    }
                    yield new State<>(levelToken, now, null, effectiveLive, true, now);
                }
                case NONE, UNAVAILABLE -> {
                    S auth = authoritativeLookup.get();
                    yield new State<>(levelToken, now, auth, effectiveLive, false, 0L);
                }
            };
        }

        if (previous.provisional()) {
            if (now == previous.readAt()) {
                return previous;
            }
            S auth = authoritativeLookup.get();
            if (effectiveLive.status() == LiveClientSelection.Status.SELECTED) {
                String expectedModel = effectiveLive.modelId();
                if (auth != null && Objects.equals(expectedModel, modelIdExtractor.apply(auth))) {
                    return new State<>(levelToken, now, auth, effectiveLive, false, 0L);
                }
                if (now - previous.provisionalSince() < PROVISIONAL_MAX_TICKS) {
                    return new State<>(levelToken, now, previous.selection(),
                            effectiveLive, true, previous.provisionalSince());
                }
                return new State<>(levelToken, now, auth, effectiveLive, false, 0L);
            }
            if (effectiveLive.status() == LiveClientSelection.Status.DISABLED) {
                if (auth == null) {
                    return new State<>(levelToken, now, null, effectiveLive, false, 0L);
                }
                if (now - previous.provisionalSince() < PROVISIONAL_MAX_TICKS) {
                    return new State<>(levelToken, now, null,
                            effectiveLive, true, previous.provisionalSince());
                }
                return new State<>(levelToken, now, auth, effectiveLive, false, 0L);
            }
            return new State<>(levelToken, now, auth, effectiveLive, false, 0L);
        }

        if (now - previous.readAt() < CACHE_TICKS) {
            return previous;
        }
        S auth = authoritativeLookup.get();
        return new State<>(levelToken, now, auth, effectiveLive, false, 0L);
    }
}
