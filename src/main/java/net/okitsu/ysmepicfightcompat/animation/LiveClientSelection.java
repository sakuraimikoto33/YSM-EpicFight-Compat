package net.okitsu.ysmepicfightcompat.animation;

/** Snapshot of official YSM's live client-side model selection state. */
public record LiveClientSelection(Status status, String modelId) {
    public enum Status {
        UNAVAILABLE,
        DISABLED,
        NONE,
        SELECTED
    }

    private static final LiveClientSelection UNAVAILABLE_INSTANCE =
            new LiveClientSelection(Status.UNAVAILABLE, null);
    private static final LiveClientSelection DISABLED_INSTANCE =
            new LiveClientSelection(Status.DISABLED, null);
    private static final LiveClientSelection NONE_INSTANCE =
            new LiveClientSelection(Status.NONE, null);

    public static LiveClientSelection unavailable() {
        return UNAVAILABLE_INSTANCE;
    }

    public static LiveClientSelection disabled() {
        return DISABLED_INSTANCE;
    }

    public static LiveClientSelection none() {
        return NONE_INSTANCE;
    }

    public static LiveClientSelection selected(String modelId) {
        if (modelId == null || modelId.isBlank()) {
            return NONE_INSTANCE;
        }
        return new LiveClientSelection(Status.SELECTED, modelId);
    }
}
