package net.okitsu.ysmepicfightcompat.network;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.player.Player;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Reads the stable serialized contract of official YSM's player capability. */
public final class PlayerSelectionNbt {
    private static final String FORGE_CAPS = "ForgeCaps";
    private static final String YSM_SELECTION = "yes_steve_model:model_id";
    private static final FastCapabilityAccess FAST_ACCESS = FastCapabilityAccess.resolve();

    public record Selection(String modelId, String textureName) {
    }

    private PlayerSelectionNbt() {
    }

    public static Selection read(Player player) {
        if (player == null) {
            return null;
        }
        if (FAST_ACCESS != null) {
            try {
                return FAST_ACCESS.read(player);
            } catch (Throwable fallbackToFullSave) {
                // Fall back to full entity NBT serialization if capability internals differ.
            }
        }
        try {
            return parse(player.saveWithoutId(new CompoundTag()));
        } catch (RuntimeException exception) {
            return null;
        }
    }

    static Selection parse(CompoundTag root) {
        if (root == null || !root.contains(FORGE_CAPS, CompoundTag.TAG_COMPOUND)) {
            return null;
        }
        return parseCapabilities(root.getCompound(FORGE_CAPS));
    }

    static Selection parseCapabilities(CompoundTag capabilities) {
        if (capabilities == null || !capabilities.contains(YSM_SELECTION, CompoundTag.TAG_COMPOUND)) {
            return null;
        }
        return parseSelected(capabilities.getCompound(YSM_SELECTION));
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

    private static final class FastCapabilityAccess {
        private final MethodHandle getCapabilities;
        private final MethodHandle dispatcherNames;
        private final MethodHandle dispatcherWriters;
        private final MethodHandle serializeNbt;
        private final MethodHandle serializeCaps;

        private FastCapabilityAccess(
                MethodHandle getCapabilities,
                MethodHandle dispatcherNames,
                MethodHandle dispatcherWriters,
                MethodHandle serializeNbt,
                MethodHandle serializeCaps) {
            this.getCapabilities = getCapabilities;
            this.dispatcherNames = dispatcherNames;
            this.dispatcherWriters = dispatcherWriters;
            this.serializeNbt = serializeNbt;
            this.serializeCaps = serializeCaps;
        }

        static FastCapabilityAccess resolve() {
            ClassLoader loader = PlayerSelectionNbt.class.getClassLoader();
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            MethodHandle getCaps = null;
            MethodHandle names = null;
            MethodHandle writers = null;
            MethodHandle serializeOne = null;
            MethodHandle serializeAllCaps = null;
            try {
                Class<?> providerClass = Class.forName(
                        "net.minecraftforge.common.capabilities.CapabilityProvider", false, loader);
                try {
                    Method serializeCapsMethod = providerClass.getDeclaredMethod("serializeCaps");
                    if (serializeCapsMethod.trySetAccessible()) {
                        serializeAllCaps = lookup.unreflect(serializeCapsMethod);
                    }
                } catch (ReflectiveOperationException ignored) {
                }
                try {
                    Method getCapabilitiesMethod = providerClass.getDeclaredMethod("getCapabilities");
                    Class<?> dispatcherClass = Class.forName(
                            "net.minecraftforge.common.capabilities.CapabilityDispatcher", false, loader);
                    Class<?> serializableClass = Class.forName(
                            "net.minecraftforge.common.util.INBTSerializable", false, loader);
                    Field namesField = dispatcherClass.getDeclaredField("names");
                    Field writersField = dispatcherClass.getDeclaredField("writers");
                    Method serializeNbtMethod = serializableClass.getDeclaredMethod("serializeNBT");
                    if (getCapabilitiesMethod.trySetAccessible()
                            && namesField.trySetAccessible()
                            && writersField.trySetAccessible()
                            && serializeNbtMethod.trySetAccessible()) {
                        getCaps = lookup.unreflect(getCapabilitiesMethod);
                        names = lookup.unreflectGetter(namesField);
                        writers = lookup.unreflectGetter(writersField);
                        serializeOne = lookup.unreflect(serializeNbtMethod);
                    }
                } catch (ReflectiveOperationException ignored) {
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
                return null;
            }
            if (getCaps == null && serializeAllCaps == null) {
                return null;
            }
            return new FastCapabilityAccess(getCaps, names, writers, serializeOne, serializeAllCaps);
        }

        Selection read(Player player) throws Throwable {
            if (getCapabilities != null) {
                Object dispatcher = getCapabilities.invoke(player);
                if (dispatcher == null) {
                    return null;
                }
                String[] names = (String[]) dispatcherNames.invoke(dispatcher);
                Object[] writers = (Object[]) dispatcherWriters.invoke(dispatcher);
                if (names != null && writers != null) {
                    int limit = Math.min(names.length, writers.length);
                    for (int index = 0; index < limit; index++) {
                        if (YSM_SELECTION.equals(names[index]) && writers[index] != null) {
                            Object serialized = serializeNbt.invoke(writers[index]);
                            return serialized instanceof CompoundTag tag ? parseSelected(tag) : null;
                        }
                    }
                    return null;
                }
            }
            CompoundTag capabilities = (CompoundTag) serializeCaps.invoke(player);
            return parseCapabilities(capabilities);
        }
    }
}
