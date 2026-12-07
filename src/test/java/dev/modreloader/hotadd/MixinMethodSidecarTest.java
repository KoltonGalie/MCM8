package dev.modreloader.hotadd;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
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

        @Override
        public boolean equals(Object other) {
            return other instanceof Host;
        }

        @Override
        public int hashCode() {
            return 1;
        }

        int read() {
            return 0;
        }
    }

    @Test
    void movesPrivateInstanceHandlerAndKeepsNestAccess() throws Throwable {
        byte[] original = hostBytes();
        byte[] mixed = mixedBytes(original, Opcodes.ACC_PRIVATE);
        byte[] fitted = MixinMethodSidecar.fit(Host.class, original, mixed, null, new Rollback());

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
        assertNull(MixinMethodSidecar.fit(Host.class, original, mixedBytes(original, Opcodes.ACC_PUBLIC),
                null, new Rollback()));
    }

    @Test
    void storesPrivatePrimitiveStateByIdentityAndPreservesItWhenRefitting() throws Throwable {
        byte[] original = hostBytes();
        byte[] mixed = withCounter(original, "counter", false);
        byte[] fitted = MixinMethodSidecar.fit(Host.class, original, mixed, null, new Rollback());
        assertNotNull(fitted);
        assertEquals(parse(original).fields.size(), parse(fitted).fields.size());

        var first = new Host();
        var equal = new Host();
        assertEquals(first, equal);
        MethodHandles.Lookup caller = MethodHandles.privateLookupIn(Host.class, MethodHandles.lookup());
        var links = fieldCalls(fitted);
        var get = MixinMethodSidecar.link(caller, links[0].name, MethodType.methodType(int.class, Host.class),
                (String) links[0].bsmArgs[0]).getTarget();
        var put = MixinMethodSidecar.link(caller, links[1].name, MethodType.methodType(void.class, Host.class, int.class),
                (String) links[1].bsmArgs[0]).getTarget();
        assertEquals(0, (int) get.invokeExact(first));
        put.invokeExact(first, 23);
        assertEquals(23, (int) get.invokeExact(first));
        assertEquals(0, (int) get.invokeExact(equal));

        var rebuilt = fieldCalls(MixinMethodSidecar.fit(Host.class, original, mixed, null, new Rollback()))[0];
        var refit = MixinMethodSidecar.link(caller, rebuilt.name, MethodType.methodType(int.class, Host.class),
                (String) rebuilt.bsmArgs[0]).getTarget();
        assertEquals(23, (int) refit.invokeExact(first));
        assertThrows(NullPointerException.class, () -> {
            put.invokeExact((Host) null, 1);
        });
    }

    @Test
    void defersFieldsWithConstructorInitialization() throws Exception {
        byte[] original = hostBytes();
        assertNull(MixinMethodSidecar.fit(Host.class, original, withCounter(original, "initialCounter", true),
                null, new Rollback()));
    }

    @Test
    void clearsNewFieldStateAfterRollback() throws Throwable {
        byte[] original = hostBytes();
        byte[] mixed = withCounter(original, "attemptCounter", false);
        var rollback = new Rollback();
        var receiver = new Host();
        var caller = MethodHandles.privateLookupIn(Host.class, MethodHandles.lookup());
        var links = fieldCalls(MixinMethodSidecar.fit(Host.class, original, mixed, null, rollback));
        var put = MixinMethodSidecar.link(caller, links[1].name, MethodType.methodType(void.class, Host.class, int.class),
                (String) links[1].bsmArgs[0]).getTarget();
        put.invokeExact(receiver, 23);
        assertEquals(java.util.List.of(), rollback.run());
        var retry = fieldCalls(MixinMethodSidecar.fit(Host.class, original, mixed, null, new Rollback()))[0];
        var read = MixinMethodSidecar.link(caller, retry.name, MethodType.methodType(int.class, Host.class),
                (String) retry.bsmArgs[0]).getTarget();
        assertEquals(0, (int) read.invokeExact(receiver));
    }

    private static byte[] withCounter(byte[] original, String name, boolean initialize) {
        var target = parse(original);
        target.fields.add(new FieldNode(Opcodes.ACC_PRIVATE, name, "I", null, null));
        MethodNode method = target.methods.stream().filter(node -> node.name.equals(initialize ? "<init>" : "read"))
                .findFirst().orElseThrow();
        var access = new org.objectweb.asm.tree.InsnList();
        access.add(new VarInsnNode(Opcodes.ALOAD, 0));
        access.add(new FieldInsnNode(Opcodes.GETFIELD, target.name, name, "I"));
        access.add(new InsnNode(Opcodes.POP));
        access.add(new VarInsnNode(Opcodes.ALOAD, 0));
        access.add(new InsnNode(Opcodes.ICONST_1));
        access.add(new FieldInsnNode(Opcodes.PUTFIELD, target.name, name, "I"));
        method.instructions.insertBefore(method.instructions.getLast(), access);
        var output = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        target.accept(output);
        return output.toByteArray();
    }

    private static InvokeDynamicInsnNode[] fieldCalls(byte[] fitted) {
        return parse(fitted).methods.stream().filter(method -> method.name.equals("read"))
                .flatMap(method -> Arrays.stream(method.instructions.toArray()))
                .filter(InvokeDynamicInsnNode.class::isInstance).map(InvokeDynamicInsnNode.class::cast)
                .toArray(InvokeDynamicInsnNode[]::new);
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
