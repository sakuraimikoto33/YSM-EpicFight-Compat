package net.okitsu.ysmepicfightcompat.render;

/** Tracks active client Screen rendering on the render thread for GUI entity previews. */
public final class ScreenRenderScope {
    private static final ThreadLocal<Integer> DEPTH = new ThreadLocal<>();

    private ScreenRenderScope() {
    }

    public static void enter() {
        Integer current = DEPTH.get();
        DEPTH.set(current == null ? 1 : current + 1);
    }

    public static void exit() {
        Integer current = DEPTH.get();
        if (current == null || current <= 1) {
            DEPTH.remove();
        } else {
            DEPTH.set(current - 1);
        }
    }

    public static void clear() {
        DEPTH.remove();
    }

    public static boolean active() {
        Integer current = DEPTH.get();
        return current != null && current > 0;
    }
}
