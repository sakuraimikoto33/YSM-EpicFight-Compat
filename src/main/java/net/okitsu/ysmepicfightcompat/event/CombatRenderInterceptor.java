package net.okitsu.ysmepicfightcompat.event;

import net.minecraft.world.entity.player.Player;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.neoforge.client.event.RenderPlayerEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.okitsu.ysmepicfightcompat.CompatMod;
import net.okitsu.ysmepicfightcompat.render.InventoryRenderScope;
import net.okitsu.ysmepicfightcompat.render.ScreenRenderScope;
import yesman.epicfight.client.ClientEngine;
import yesman.epicfight.client.events.engine.RenderEngine;
import yesman.epicfight.client.world.capabilites.entitypatch.player.LocalPlayerPatch;
import yesman.epicfight.world.capabilities.EpicFightCapabilities;
import yesman.epicfight.world.capabilities.entitypatch.LivingEntityPatch;

/** Gives Epic Fight ownership of combat frames before official YSM's normal renderer runs. */
@EventBusSubscriber(modid = CompatMod.MOD_ID,
        bus = EventBusSubscriber.Bus.GAME, value = Dist.CLIENT)
public final class CombatRenderInterceptor {
    private CombatRenderInterceptor() {
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void beforeScreenRender(ScreenEvent.Render.Pre event) {
        ScreenRenderScope.enter();
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void afterScreenRender(ScreenEvent.Render.Post event) {
        ScreenRenderScope.exit();
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void beforePlayer(RenderPlayerEvent.Pre event) {
        Player player = event.getEntity();
        LivingEntityPatch<?> patch = EpicFightCapabilities.getEntityPatch(
                player, LivingEntityPatch.class);
        if (patch == null || !patch.overrideRender()
                || ClientEngine.getInstance().isVanillaModelDebuggingMode()) {
            return;
        }

        float frameTime = event.getPartialTick();
        RenderEngine engine = RenderEngine.getInstance();
        boolean inventoryScopePending = InventoryRenderScope.pending(player);
        boolean guiPreview = isGuiPreview(
                inventoryScopePending, ScreenRenderScope.active(), frameTime);
        if (guiPreview && patch instanceof LocalPlayerPatch local) {
            renderGuiPlayer(event, engine, player, patch, local, frameTime, !inventoryScopePending);
        } else if (guiPreview) {
            renderScopedGuiEntity(event, engine, player, patch, frameTime, !inventoryScopePending);
        } else {
            engine.renderEntityArmatureModel(player, patch, event.getRenderer(),
                    event.getMultiBufferSource(), event.getPoseStack(), event.getPackedLight(), frameTime);
        }
        event.setCanceled(true);
    }

    static boolean isGuiPreview(boolean inventoryScopePending,
                                boolean screenRenderActive,
                                float partialTick) {
        return inventoryScopePending || screenRenderActive
                || partialTick == 0.0F || partialTick == 1.0F;
    }

    private static void renderGuiPlayer(RenderPlayerEvent.Pre event, RenderEngine engine,
                                        Player player, LivingEntityPatch<?> patch,
                                        LocalPlayerPatch local, float frameTime,
                                        boolean openInventoryScope) {
        InventoryRenderScope.Token scope = openInventoryScope
                ? InventoryRenderScope.open(player) : null;
        float savedYaw = local.getModelYRot();
        float savedYRotO = player.yRotO;
        float savedYBodyRotO = player.yBodyRotO;
        float savedXRotO = player.xRotO;
        float savedYHeadRotO = player.yHeadRotO;
        player.yRotO = player.getYRot();
        player.yBodyRotO = player.yBodyRot;
        player.xRotO = player.getXRot();
        player.yHeadRotO = player.yHeadRot;
        local.setModelYRotInGui(player.getYRot());
        event.getPoseStack().translate(0.0D, 0.1D, 0.0D);
        try {
            engine.renderEntityArmatureModel(player, patch, event.getRenderer(),
                    event.getMultiBufferSource(), event.getPoseStack(), event.getPackedLight(), frameTime);
        } finally {
            player.yRotO = savedYRotO;
            player.yBodyRotO = savedYBodyRotO;
            player.xRotO = savedXRotO;
            player.yHeadRotO = savedYHeadRotO;
            try {
                local.disableModelYRotInGui(savedYaw);
            } finally {
                if (scope != null) {
                    scope.close();
                }
            }
        }
    }

    private static void renderScopedGuiEntity(RenderPlayerEvent.Pre event, RenderEngine engine,
                                              Player player, LivingEntityPatch<?> patch,
                                              float frameTime, boolean openInventoryScope) {
        InventoryRenderScope.Token scope = openInventoryScope
                ? InventoryRenderScope.open(player) : null;
        float savedYRotO = player.yRotO;
        float savedYBodyRotO = player.yBodyRotO;
        float savedXRotO = player.xRotO;
        float savedYHeadRotO = player.yHeadRotO;
        player.yRotO = player.getYRot();
        player.yBodyRotO = player.yBodyRot;
        player.xRotO = player.getXRot();
        player.yHeadRotO = player.yHeadRot;
        try {
            engine.renderEntityArmatureModel(player, patch, event.getRenderer(),
                    event.getMultiBufferSource(), event.getPoseStack(), event.getPackedLight(), frameTime);
        } finally {
            player.yRotO = savedYRotO;
            player.yBodyRotO = savedYBodyRotO;
            player.xRotO = savedXRotO;
            player.yHeadRotO = savedYHeadRotO;
            if (scope != null) {
                scope.close();
            }
        }
    }
}
