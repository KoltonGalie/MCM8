package dev.modreloader.hotadd;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MixinMethodSidecarTest {
    static final class Host {
        private int number = 17;

        int read() {
            return 0;
        }
    }

    @Test
    void movesPrivateInstanceHandlerAndKeepsNestAccess() throws Throwable {
        byte[] original = hostBytes();
        byte[] mixed = mixedBytes(original, Opcodes.ACC_PRIVATE);
        byte[] fitted = MixinMethodSidecar.fit(Host.class, original, mixed, null);

        assertNotNull(fitted);
        assertFalse(MixinMethodSidecar.changesMethods(original, fitted));
        MethodNode read = parse(fitted).methods.stream()
                .filter(method -> method.name.equals("read")).findFirst().orElseThrow();
        InvokeDynamicInsnNode invoke = Arrays.stream(read.instructions.toArray())
                .filter(InvokeDynamicInsnNode.class::isInstance).map(InvokeDynamicInsnNode.class::cast)
                .findFirst().orElseThrow();
        var site = MixinMethodSidecar.link(MethodHandles.privateLookupIn(Host.class, MethodHandles.lookup()),
                invoke.name, MethodType.methodType(int.class, Host.class), (String) invoke.bsmArgs[0]);
        assertEquals(17, (int) site.getTarget().invokeExact(new Host()));
        assertThrows(NullPointerException.class, () -> {
            int ignored = (int) site.getTarget().invokeExact((Host) null);
        });
    }

    @Test
    void refusesExternallyCallableNewMethod() throws Exception {
        byte[] original = hostBytes();
        assertNull(MixinMethodSidecar.fit(Host.class, original, mixedBytes(original, Opcodes.ACC_PUBLIC), null));
    }

    private static byte[] hostBytes() throws Exception {
        try (var stream = Host.class.getResourceAsStream("/" + Type.getInternalName(Host.class) + ".class")) {
            return stream.readAllBytes();
        }
    }

    private static byte[] mixedBytes(byte[] original, int handlerAccess) {
        ClassNode target = parse(original);
        MethodNode handler = new MethodNode(handlerAccess, "added", "()I", null, null);
        handler.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        handler.instructions.add(new FieldInsnNode(Opcodes.GETFIELD, target.name, "number", "I"));
        handler.instructions.add(new InsnNode(Opcodes.IRETURN));
        target.methods.add(handler);
        MethodNode read = target.methods.stream().filter(method -> method.name.equals("read"))
                .findFirst().orElseThrow();
        read.instructions.clear();
        read.localVariables = null;
        read.instructions.add(new VarInsnNode(Opcodes.ALOAD, 0));
        read.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, target.name, "added", "()I", false));
        read.instructions.add(new InsnNode(Opcodes.IRETURN));
        var output = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        target.accept(output);
        return output.toByteArray();
    }

    private static ClassNode parse(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        return node;
    }
}
