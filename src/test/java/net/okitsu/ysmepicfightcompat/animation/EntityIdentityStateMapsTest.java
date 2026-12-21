package net.okitsu.ysmepicfightcompat.animation;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards against Entity.equals() collisions across dimension changes and respawns,
 * where Minecraft reuses the same entity ID on a replacement LocalPlayer instance.
 */
class EntityIdentityStateMapsTest {
    private static final List<String> ENTITY_STATE_CLASSES = List.of(
            "net/okitsu/ysmepicfightcompat/animation/ParallelAnimationProgram",
            "net/okitsu/ysmepicfightcompat/animation/ClientScriptEvents",
            "net/okitsu/ysmepicfightcompat/animation/ClientSoundOutput",
            "net/okitsu/ysmepicfightcompat/animation/ClientParticleOutput",
            "net/okitsu/ysmepicfightcompat/mesh/MovementPoseTransition",
            "net/okitsu/ysmepicfightcompat/mesh/CombatMeshCache");

    @Test
    void entityScopedStateMapsUseWeakIdentityKeysInsteadOfWeakHashMap() throws IOException {
        for (String internalName : ENTITY_STATE_CLASSES) {
            AtomicBoolean usesWeakHashMap = new AtomicBoolean();
            AtomicBoolean usesWeakIdentityKey = new AtomicBoolean();
            try (InputStream stream = EntityIdentityStateMapsTest.class.getClassLoader()
                    .getResourceAsStream(internalName + ".class")) {
                assertNotNull(stream, internalName);
                new ClassReader(stream).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                     String signature, String[] exceptions) {
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override
                            public void visitTypeInsn(int opcode, String type) {
                                if ("java/util/WeakHashMap".equals(type)) {
                                    usesWeakHashMap.set(true);
                                } else if ("net/okitsu/ysmepicfightcompat/animation/WeakIdentityKey".equals(type)) {
                                    usesWeakIdentityKey.set(true);
                                }
                            }
                        };
                    }
                }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            }
            assertFalse(usesWeakHashMap.get(),
                    internalName + " must not key entity state in WeakHashMap (Entity#equals compares only entity ID)");
            assertTrue(usesWeakIdentityKey.get(),
                    internalName + " must key entity state with WeakIdentityKey");
        }
    }

    @Test
    void clientMaintenanceEventsReleasesReplacedLocalPlayerOnClone() throws IOException {
        AtomicBoolean hasCloneHandler = new AtomicBoolean();
        String maintenanceClass = "net/okitsu/ysmepicfightcompat/event/ClientMaintenanceEvents";
        try (InputStream stream = EntityIdentityStateMapsTest.class.getClassLoader()
                .getResourceAsStream(maintenanceClass + ".class")) {
            assertNotNull(stream, maintenanceClass);
            new ClassReader(stream).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    if ("(Lnet/neoforged/neoforge/client/event/ClientPlayerNetworkEvent$Clone;)V".equals(descriptor)) {
                        hasCloneHandler.set(true);
                    }
                    return null;
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        assertTrue(hasCloneHandler.get(),
                "ClientMaintenanceEvents must handle ClientPlayerNetworkEvent.Clone to release old LocalPlayer state");
    }
}
