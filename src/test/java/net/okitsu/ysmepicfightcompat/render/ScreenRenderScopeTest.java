package net.okitsu.ysmepicfightcompat.render;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScreenRenderScopeTest {
    @AfterEach
    void tearDown() {
        ScreenRenderScope.clear();
    }

    @Test
    void tracksNestedScreenRenderPasses() {
        assertFalse(ScreenRenderScope.active());
        ScreenRenderScope.enter();
        assertTrue(ScreenRenderScope.active());
        ScreenRenderScope.enter();
        assertTrue(ScreenRenderScope.active());
        ScreenRenderScope.exit();
        assertTrue(ScreenRenderScope.active());
        ScreenRenderScope.exit();
        assertFalse(ScreenRenderScope.active());
    }

    @Test
    void unmatchedExitAndClearDoNotUnderflow() {
        ScreenRenderScope.exit();
        assertFalse(ScreenRenderScope.active());
        ScreenRenderScope.enter();
        ScreenRenderScope.enter();
        ScreenRenderScope.clear();
        assertFalse(ScreenRenderScope.active());
        ScreenRenderScope.enter();
        assertTrue(ScreenRenderScope.active());
        ScreenRenderScope.exit();
        assertFalse(ScreenRenderScope.active());
    }

    @Test
    void stateIsIsolatedPerThread() throws InterruptedException {
        ScreenRenderScope.enter();
        AtomicBoolean otherThreadActive = new AtomicBoolean(true);
        Thread worker = new Thread(() -> otherThreadActive.set(ScreenRenderScope.active()));
        worker.start();
        worker.join();
        assertFalse(otherThreadActive.get());
        assertTrue(ScreenRenderScope.active());
    }
}
