package net.okitsu.ysmepicfightcompat.network;

import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class PlayerSelectionNbtTest {
    @Test
    void readsTheStableSerializedOfficialSelection() {
        PlayerSelectionNbt.Selection selection = PlayerSelectionNbt.parse(
                tag("example:model", "blue", false));

        assertEquals("example:model", selection.modelId());
        assertEquals("blue", selection.textureName());

        CompoundTag attachments = new CompoundTag();
        attachments.put("yes_steve_model:model_id", selectedTag("example:direct", "crimson", false));
        PlayerSelectionNbt.Selection parsedDirect = PlayerSelectionNbt.parseAttachments(attachments);
        assertEquals("example:direct", parsedDirect.modelId());
        assertEquals("crimson", parsedDirect.textureName());
    }

    @Test
    void disabledAndIncompleteSelectionsAreNotActive() {
        assertNull(PlayerSelectionNbt.parse(tag("example:model", "blue", true)));
        assertNull(PlayerSelectionNbt.parse(new CompoundTag()));
        assertNull(PlayerSelectionNbt.parseAttachments(null));
        assertNull(PlayerSelectionNbt.parseAttachments(new CompoundTag()));
        assertNull(PlayerSelectionNbt.parseSelected(null));
        assertNull(PlayerSelectionNbt.parseSelected(selectedTag("example:model", "blue", true)));
        assertNull(PlayerSelectionNbt.parseSelected(selectedTag("", "blue", false)));
    }

    private static CompoundTag selectedTag(String modelId, String texture, boolean disabled) {
        CompoundTag selected = new CompoundTag();
        selected.putString("model_id", modelId);
        selected.putString("select_texture", texture);
        selected.putBoolean("disabled", disabled);
        return selected;
    }

    private static CompoundTag tag(String modelId, String texture, boolean disabled) {
        CompoundTag attachments = new CompoundTag();
        attachments.put("yes_steve_model:model_id", selectedTag(modelId, texture, disabled));
        CompoundTag root = new CompoundTag();
        root.put("neoforge:attachments", attachments);
        return root;
    }
}
