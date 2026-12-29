package net.okitsu.ysmepicfightcompat.mixin;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Guards the primary-body injection against Epic Fight's additional overlay draw. */
class PatchedLivingEntityRendererMixinTest {
    private static final String MIXIN_CLASS =
            "net/okitsu/ysmepicfightcompat/mixin/PatchedLivingEntityRendererMixin.class";
    private static final String EPIC_FIGHT_RENDERER_CLASS =
            "yesman/epicfight/client/renderer/patched/entity/PatchedLivingEntityRenderer.class";
    private static final String OVERLAY_COORD_OWNER =
            "yesman/epicfight/client/renderer/patched/entity/PatchedLivingEntityRenderer";
    private static final String OVERLAY_COORD_DESCRIPTOR =
            "(Lnet/minecraft/world/entity/LivingEntity;"
                    + "Lyesman/epicfight/world/capabilities/entitypatch/LivingEntityPatch;F)I";

    @Test
    void primaryBodyInjectionSelectsOnlyTheFirstGetOverlayCoordInvocation() throws IOException {
        AtomicInteger injectAnnotations = new AtomicInteger();
        AtomicInteger atAnnotations = new AtomicInteger();
        AtomicInteger require = new AtomicInteger(-1);
        AtomicInteger expect = new AtomicInteger(-1);
        AtomicInteger allow = new AtomicInteger(-1);
        AtomicInteger ordinal = new AtomicInteger(-1);
        AtomicReference<String> atValue = new AtomicReference<>();
        AtomicReference<String> target = new AtomicReference<>();

        try (InputStream stream = resource(MIXIN_CLASS)) {
            new ClassReader(stream).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    if (!name.equals("ysmCompat$armPrimaryBodyDraw")) return null;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                            if (!descriptor.equals("Lorg/spongepowered/asm/mixin/injection/Inject;")) {
                                return null;
                            }
                            injectAnnotations.incrementAndGet();
                            return new AnnotationVisitor(Opcodes.ASM9) {
                                @Override
                                public void visit(String key, Object value) {
                                    switch (key) {
                                        case "require" -> require.set((Integer) value);
                                        case "expect" -> expect.set((Integer) value);
                                        case "allow" -> allow.set((Integer) value);
                                        default -> { }
                                    }
                                }

                                @Override
                                public AnnotationVisitor visitArray(String key) {
                                    if (!key.equals("at")) return null;
                                    return new AnnotationVisitor(Opcodes.ASM9) {
                                        @Override
                                        public AnnotationVisitor visitAnnotation(String ignored,
                                                                                  String annotationDescriptor) {
                                            if (!annotationDescriptor.equals(
                                                    "Lorg/spongepowered/asm/mixin/injection/At;")) {
                                                return null;
                                            }
                                            atAnnotations.incrementAndGet();
                                            return new AnnotationVisitor(Opcodes.ASM9) {
                                                @Override
                                                public void visit(String atKey, Object value) {
                                                    switch (atKey) {
                                                        case "value" -> atValue.set((String) value);
                                                        case "target" -> target.set((String) value);
                                                        case "ordinal" -> ordinal.set((Integer) value);
                                                        default -> { }
                                                    }
                                                }
                                            };
                                        }
                                    };
                                }
                            };
                        }
                    };
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }

        assertEquals(1, injectAnnotations.get());
        assertEquals(1, atAnnotations.get());
        assertEquals("INVOKE", atValue.get());
        assertEquals("L" + OVERLAY_COORD_OWNER + ";getOverlayCoord" + OVERLAY_COORD_DESCRIPTOR,
                target.get());
        assertEquals(0, ordinal.get(), "Only the initial base-body draw may arm the token");
        assertEquals(1, require.get());
        assertEquals(1, expect.get());
        assertEquals(1, allow.get());
    }

    @Test
    void epicFightRendererHasAtLeastOneOverlayCoordinateCallSite() throws IOException {
        AtomicInteger callSites = new AtomicInteger();

        try (InputStream stream = resource(EPIC_FIGHT_RENDERER_CLASS)) {
            new ClassReader(stream).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    if (!name.equals("render")) return null;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String methodName,
                                                    String methodDescriptor, boolean isInterface) {
                            if (owner.equals(OVERLAY_COORD_OWNER)
                                    && methodName.equals("getOverlayCoord")
                                    && methodDescriptor.equals(OVERLAY_COORD_DESCRIPTOR)) {
                                callSites.incrementAndGet();
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }

        assertTrue(callSites.get() >= 1,
                "The Epic Fight renderer must retain its base-body getOverlayCoord call");
    }

    private static InputStream resource(String name) {
        InputStream stream = PatchedLivingEntityRendererMixinTest.class
                .getClassLoader().getResourceAsStream(name);
        assertNotNull(stream, "Missing classpath resource " + name);
        return stream;
    }
}
