package net.okitsu.ysmepicfightcompat.render;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** Checks the narrow draw-order seams against the installed Epic Fight dependency. */
class ModelLayerHookContractTest {
    private static final String RENDERER =
            "yesman/epicfight/client/renderer/patched/entity/PatchedLivingEntityRenderer";
    private static final String MIXIN =
            "net/okitsu/ysmepicfightcompat/mixin/PatchedLivingEntityRendererMixin";
    private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
    private static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
    private static final String CALLBACK_INFO =
            "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
    private static final String RENDER =
            "render(Lnet/minecraft/world/entity/LivingEntity;" +
                    "Lyesman/epicfight/world/capabilities/entitypatch/LivingEntityPatch;" +
                    "Lnet/minecraft/client/renderer/entity/LivingEntityRenderer;" +
                    "Lnet/minecraft/client/renderer/MultiBufferSource;" +
                    "Lcom/mojang/blaze3d/vertex/PoseStack;IF)V";
    private static final String GET_OVERLAY_COORD =
            "Lyesman/epicfight/client/renderer/patched/entity/PatchedLivingEntityRenderer;" +
                    "getOverlayCoord(Lnet/minecraft/world/entity/LivingEntity;" +
                    "Lyesman/epicfight/world/capabilities/entitypatch/LivingEntityPatch;F)I";
    private static final String MESH_DRAW =
            "Lyesman/epicfight/api/client/model/SkinnedMesh;draw(" +
                    "Lcom/mojang/blaze3d/vertex/PoseStack;" +
                    "Lnet/minecraft/client/renderer/MultiBufferSource;" +
                    "Lnet/minecraft/client/renderer/RenderType;IFFFFI" +
                    "Lyesman/epicfight/api/model/Armature;" +
                    "[Lyesman/epicfight/api/utils/math/OpenMatrix4f;)V";
    private static final String LIST_DECORATION_OVERLAYS =
            "Lyesman/epicfight/world/capabilities/entitypatch/EntityDecorations;" +
                    "listDecorationOverlays()Ljava/util/stream/Stream;";
    private static final String RENDER_LAYER =
            "Lyesman/epicfight/client/renderer/patched/entity/PatchedLivingEntityRenderer;" +
                    "renderLayer(Lnet/minecraft/client/renderer/entity/LivingEntityRenderer;" +
                    "Lyesman/epicfight/world/capabilities/entitypatch/LivingEntityPatch;" +
                    "Lnet/minecraft/world/entity/LivingEntity;" +
                    "[Lyesman/epicfight/api/utils/math/OpenMatrix4f;" +
                    "Lnet/minecraft/client/renderer/MultiBufferSource;" +
                    "Lcom/mojang/blaze3d/vertex/PoseStack;IF)V";

    @Test
    void bracketsPrimaryBodyDrawWithoutRedirectingSkinnedMeshDraw() throws IOException {
        List<Hook> allHooks = allHooks();
        assertTrue(allHooks.stream().noneMatch(hook ->
                        hook.target != null && hook.target.startsWith(
                                "Lyesman/epicfight/api/client/model/SkinnedMesh;")),
                "SkinnedMesh#draw must not be redirected so third-party equipment renderers can attach");

        List<Hook> renderInvokeHooks = allHooks.stream()
                .filter(hook -> hook.methods.equals(List.of(RENDER)) && "INVOKE".equals(hook.at))
                .toList();
        assertEquals(3, renderInvokeHooks.size());
        assertEquals(Set.of("ysmCompat$armPrimaryBodyDraw",
                        "ysmCompat$disarmPrimaryBodyDraw",
                        "ysmCompat$renderRemainingLayers"),
                renderInvokeHooks.stream().map(hook -> hook.handler).collect(Collectors.toSet()));

        for (Hook hook : renderInvokeHooks) {
            assertFalse(hook.remap);
            assertFalse(hook.targetRemap);
            assertFalse(hook.cancellable);
            assertEquals(1, hook.require);
            assertEquals(1, hook.expect);
            if (hook.annotation.equals(INJECT)) {
                assertEquals(1, hook.allow);
            }
            int[] matchingMethods = {0};
            int[] matchingInvocations = {0};
            read(RENDERER, new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                                                 String signature, String[] exceptions) {
                    if (!(name + descriptor).equals(RENDER)) {
                        return null;
                    }
                    matchingMethods[0]++;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String method,
                                                    String desc, boolean isInterface) {
                            if (hook.target.equals("L" + owner + ";" + method + desc)) {
                                assertEquals(Opcodes.INVOKEVIRTUAL, opcode);
                                matchingInvocations[0]++;
                                assertHandlerArguments(hook, owner, desc);
                            }
                        }
                    };
                }
            });
            assertEquals(1, matchingMethods[0]);
            if (hook.ordinal >= 0) {
                assertTrue(matchingInvocations[0] > hook.ordinal,
                        hook.target + " does not contain selected invocation ordinal " + hook.ordinal);
            } else {
                assertEquals(1, matchingInvocations[0], hook.target);
            }
        }

        List<String> sequence = new ArrayList<>();
        Set<String> trackedTargets = Set.of(
                GET_OVERLAY_COORD, MESH_DRAW, LIST_DECORATION_OVERLAYS, RENDER_LAYER);
        read(RENDERER, new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                if (!(name + descriptor).equals(RENDER)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method,
                                                String desc, boolean isInterface) {
                        String call = "L" + owner + ";" + method + desc;
                        if (trackedTargets.contains(call)) {
                            sequence.add(call);
                        }
                    }
                };
            }
        });
        int primaryOverlayCoord = sequence.indexOf(GET_OVERLAY_COORD);
        int firstBodyDraw = sequence.indexOf(MESH_DRAW);
        int decorationOverlays = sequence.indexOf(LIST_DECORATION_OVERLAYS);
        int renderLayers = sequence.indexOf(RENDER_LAYER);
        assertTrue(primaryOverlayCoord >= 0, "The primary body pass must compute its overlay coordinate");
        assertTrue(firstBodyDraw > primaryOverlayCoord, "The primary body mesh must draw after its overlay coordinate is computed");
        assertTrue(decorationOverlays > sequence.lastIndexOf(MESH_DRAW),
                "All direct body/model-overlay mesh draws must finish before decoration overlays");
        assertTrue(renderLayers > decorationOverlays, "Living entity layers must render after decoration overlays");
    }

    @Test
    void decorationDrawsNeverInvokeOverlayCoordOrReenterPrimaryBodyHooks() throws IOException {
        List<Hook> allHooks = allHooks();
        int[] decorationDraws = {0};
        int[] armOrDisarmCalls = {0};
        read(RENDERER, new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                if (!name.startsWith("lambda$render$")) {
                    return null;
                }
                for (Hook hook : allHooks) {
                    assertFalse(hook.methods.contains(name + descriptor));
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method,
                                                String desc, boolean isInterface) {
                        String call = "L" + owner + ";" + method + desc;
                        if (MESH_DRAW.equals(call)) {
                            decorationDraws[0]++;
                        }
                        if (GET_OVERLAY_COORD.equals(call)
                                || LIST_DECORATION_OVERLAYS.equals(call)) {
                            armOrDisarmCalls[0]++;
                        }
                    }
                };
            }
        });
        assertEquals(1, decorationDraws[0]);
        assertEquals(0, armOrDisarmCalls[0]);
    }

    @Test
    void shadowLayerMethodHasTheExactErasedDescriptorAndVisibility() throws IOException {
        Map<String, Integer> methods = new HashMap<>();
        read(RENDERER, new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                methods.put(name + descriptor, access);
                return null;
            }
        });
        int[] shadows = {0};
        read(MIXIN, new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public AnnotationVisitor visitAnnotation(String annotation, boolean visible) {
                        if (annotation.equals("Lorg/spongepowered/asm/mixin/Shadow;")) {
                            shadows[0]++;
                            assertEquals("renderLayer", name);
                            Integer targetAccess = methods.get(name + descriptor);
                            assertNotNull(targetAccess, "The shadow must exist in Epic Fight");
                            assertNotEquals(0, targetAccess & Opcodes.ACC_PROTECTED);
                            assertEquals(0, targetAccess & Opcodes.ACC_STATIC);
                            assertNotEquals(0, access & Opcodes.ACC_ABSTRACT);
                        }
                        return null;
                    }
                };
            }
        });
        assertEquals(1, shadows[0]);
    }

    @Test
    void outlineFlushAccessorTargetsOnlyTheSuppliedNormalDelegate() throws IOException {
        String descriptor = "Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;";
        int[] fields = {0};
        read("net/minecraft/client/renderer/OutlineBufferSource", new ClassVisitor(Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.FieldVisitor visitField(int access, String name,
                    String desc, String signature, Object value) {
                if (name.equals("bufferSource")) {
                    fields[0]++;
                    assertEquals(descriptor, desc);
                    assertEquals(0, access & Opcodes.ACC_STATIC);
                }
                return null;
            }
        });
        int[] accessors = {0};
        read("net/okitsu/ysmepicfightcompat/mixin/OutlineBufferSourceAccessor",
                new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public MethodVisitor visitMethod(int access, String name, String desc,
                                                     String signature, String[] exceptions) {
                        assertEquals("ysmCompat$bufferSource", name);
                        assertEquals("()" + descriptor, desc);
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override
                            public AnnotationVisitor visitAnnotation(String annotation, boolean visible) {
                                if (!annotation.equals("Lorg/spongepowered/asm/mixin/gen/Accessor;")) {
                                    return null;
                                }
                                accessors[0]++;
                                return new AnnotationVisitor(Opcodes.ASM9) {
                                    @Override
                                    public void visit(String key, Object value) {
                                        if (key.equals("value")) {
                                            assertEquals("bufferSource", value);
                                        }
                                        assertNotEquals("remap", key);
                                    }
                                };
                            }
                        };
                    }
                });
        assertEquals(1, fields[0]);
        assertEquals(1, accessors[0]);
    }

    private static void assertHandlerArguments(Hook hook, String owner, String invocationDescriptor) {
        List<Type> expected = new ArrayList<>();
        if (hook.annotation.equals(INJECT)) {
            expected.addAll(Arrays.asList(Type.getArgumentTypes(RENDER.substring("render".length()))));
            expected.add(Type.getType(CALLBACK_INFO));
        } else {
            expected.add(Type.getObjectType(owner));
            expected.addAll(Arrays.asList(Type.getArgumentTypes(invocationDescriptor)));
        }
        assertEquals(expected, Arrays.asList(Type.getArgumentTypes(hook.descriptor)));
        assertEquals(Type.VOID_TYPE, Type.getReturnType(hook.descriptor));
    }

    private static List<Hook> allHooks() throws IOException {
        List<Hook> result = new ArrayList<>();
        read(MIXIN, new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public AnnotationVisitor visitAnnotation(String annotation, boolean visible) {
                        if (!annotation.equals(INJECT) && !annotation.equals(REDIRECT)) {
                            return null;
                        }
                        Hook hook = new Hook(annotation, name, descriptor);
                        result.add(hook);
                        return new AnnotationVisitor(Opcodes.ASM9) {
                            @Override
                            public void visit(String key, Object value) {
                                switch (key) {
                                    case "require" -> hook.require = (Integer) value;
                                    case "expect" -> hook.expect = (Integer) value;
                                    case "allow" -> hook.allow = (Integer) value;
                                    case "remap" -> hook.remap = (Boolean) value;
                                    case "cancellable" -> hook.cancellable = (Boolean) value;
                                    default -> { }
                                }
                            }

                            @Override
                            public AnnotationVisitor visitAnnotation(String key, String desc) {
                                return "at".equals(key) ? visitAt(hook) : null;
                            }

                            @Override
                            public AnnotationVisitor visitArray(String key) {
                                return new AnnotationVisitor(Opcodes.ASM9) {
                                    @Override
                                    public void visit(String ignored, Object value) {
                                        if ("method".equals(key)) {
                                            hook.methods.add((String) value);
                                        }
                                    }

                                    @Override
                                    public AnnotationVisitor visitAnnotation(String ignored, String desc) {
                                        return "at".equals(key) ? visitAt(hook) : null;
                                    }
                                };
                            }
                        };
                    }
                };
            }
        });
        return result;
    }

    private static AnnotationVisitor visitAt(Hook hook) {
        return new AnnotationVisitor(Opcodes.ASM9) {
            @Override
            public void visit(String attribute, Object value) {
                switch (attribute) {
                    case "value" -> hook.at = (String) value;
                    case "target" -> hook.target = (String) value;
                    case "ordinal" -> hook.ordinal = (Integer) value;
                    case "remap" -> hook.targetRemap = (Boolean) value;
                    default -> { }
                }
            }
        };
    }

    private static void read(String type, ClassVisitor visitor) throws IOException {
        try (InputStream stream = ModelLayerHookContractTest.class.getClassLoader()
                .getResourceAsStream(type + ".class")) {
            assertNotNull(stream, type);
            new ClassReader(stream).accept(visitor, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
    }

    private static final class Hook {
        private final String annotation;
        private final String handler;
        private final String descriptor;
        private final List<String> methods = new ArrayList<>();
        private String at;
        private String target;
        private int ordinal = -1;
        private boolean remap = true;
        private boolean targetRemap = true;
        private boolean cancellable;
        private int require;
        private int expect;
        private int allow;

        private Hook(String annotation, String handler, String descriptor) {
            this.annotation = annotation;
            this.handler = handler;
            this.descriptor = descriptor;
        }
    }
}
