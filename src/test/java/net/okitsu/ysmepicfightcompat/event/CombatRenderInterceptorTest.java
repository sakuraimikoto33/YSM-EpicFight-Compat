package net.okitsu.ysmepicfightcompat.event;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CombatRenderInterceptorTest {
    @Test
    void detectsGuiPreviewsFromScopeOrStaticPartialTick() {
        assertFalse(CombatRenderInterceptor.isGuiPreview(false, false, 0.5F));
        assertTrue(CombatRenderInterceptor.isGuiPreview(true, false, 0.5F));
        assertTrue(CombatRenderInterceptor.isGuiPreview(false, true, 0.5F));
        assertTrue(CombatRenderInterceptor.isGuiPreview(false, false, 0.0F));
        assertTrue(CombatRenderInterceptor.isGuiPreview(false, false, 1.0F));
    }
}
