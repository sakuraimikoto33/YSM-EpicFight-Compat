package net.okitsu.ysmepicfightcompat.network;

import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.player.Player;
import net.neoforged.neoforge.attachment.AttachmentHolder;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;

/** Reads the stable serialized contract of official YSM's player attachment. */
public final class PlayerSelectionNbt {
    private static final String YSM_SELECTION = "yes_steve_model:model_id";
    private static final MethodHandle SERIALIZE_ATTACHMENTS = resolveSerializeAttachments();

    public record Selection(String modelId, String textureName) {
    }

    private PlayerSelectionNbt() {
    }

    public static Selection read(Player player) {
        if (player == null) {
            return null;
        }
        if (SERIALIZE_ATTACHMENTS != null) {
            try {
                CompoundTag attachments = (CompoundTag) SERIALIZE_ATTACHMENTS.invoke(
                        player, player.registryAccess());
                return parseAttachments(attachments);
            } catch (Throwable fallbackToFullSave) {
                // Fall back to full entity NBT serialization if attachment internals differ.
            }
        }
        try {
            return parse(player.saveWithoutId(new CompoundTag()));
        } catch (RuntimeException exception) {
            return null;
        }
    }

    static Selection parse(CompoundTag root) {
        if (root == null || !root.contains(
                AttachmentHolder.ATTACHMENTS_NBT_KEY, CompoundTag.TAG_COMPOUND)) {
            return null;
        }
        return parseAttachments(root.getCompound(AttachmentHolder.ATTACHMENTS_NBT_KEY));
    }

    static Selection parseAttachments(CompoundTag attachments) {
        if (attachments == null || !attachments.contains(YSM_SELECTION, CompoundTag.TAG_COMPOUND)) {
            return null;
        }
        return parseSelected(attachments.getCompound(YSM_SELECTION));
    }

    static Selection parseSelected(CompoundTag selected) {
        if (selected == null
                || selected.getBoolean("disabled")
                || !selected.contains("model_id", CompoundTag.TAG_STRING)
                || !selected.contains("select_texture", CompoundTag.TAG_STRING)) {
            return null;
        }
        String model = selected.getString("model_id");
        return model.isEmpty() ? null
                : new Selection(model, selected.getString("select_texture"));
    }

    private static MethodHandle resolveSerializeAttachments() {
        try {
            Method method = AttachmentHolder.class.getDeclaredMethod(
                    "serializeAttachments", HolderLookup.Provider.class);
            if (!method.trySetAccessible()) {
                return null;
            }
            return MethodHandles.lookup().unreflect(method);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }
}
