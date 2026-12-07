package dev.modreloader.hotadd;

import dev.modreloader.reflect.UnsafeAccess;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.lang.instrument.Instrumentation;
import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.HashMap;
import java.util.Objects;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Keeps private injected methods off classes whose schemas the JVM cannot change. */
public final class MixinMethodSidecar {
    private static final String BOOTSTRAP_OWNER = Type.getInternalName(MixinMethodSidecar.class);
    private static final Handle BOOTSTRAP = new Handle(Opcodes.H_INVOKESTATIC, BOOTSTRAP_OWNER, "link",
            MethodType.methodType(CallSite.class, MethodHandles.Lookup.class, String.class,
                    MethodType.class, String.class).descriptorString(), false);
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final ClassValue<Map<String, MethodHandle>> TARGETS = new ClassValue<>() {
        @Override
        protected Map<String, MethodHandle> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    private record Signature(String name, String descriptor) {
        Signature(MethodNode method) {
            this(method.name, method.desc);
        }
    }

    private record Moved(String name, String descriptor, String id, boolean receiver) {}

    private MixinMethodSidecar() {}

    public static CallSite link(MethodHandles.Lookup caller, String name, MethodType type, String id) {
        MethodHandle method = TARGETS.get(caller.lookupClass()).get(id);
        if (method == null || !method.type().equals(type)) {
            throw new BootstrapMethodError("Unlinked live mixin method " + name);
        }
        return new ConstantCallSite(method);
    }

    static boolean changesMethods(byte[] original, byte[] mixed) {
        ClassNode before = read(original, ClassReader.SKIP_CODE);
        ClassNode after = read(mixed, ClassReader.SKIP_CODE);
        return !methods(before).equals(methods(after));
    }

    static byte[] fit(Class<?> host, byte[] original, byte[] mixed, Instrumentation instrumentation, Rollback rollback)
            throws ReflectiveOperationException {
        ClassNode before = read(original, 0);
        ClassNode after = read(mixed, 0);
        if (host.isInterface() || before.access != after.access || !Objects.equals(before.superName, after.superName)
                || !before.interfaces.equals(after.interfaces)) {
            return null;
        }

        Map<Signature, Integer> existing = methods(before);
        Map<Signature, Integer> mixedMethods = methods(after);
        if (!mixedMethods.entrySet().containsAll(existing.entrySet())) return null;

        ClassNode sidecar = new ClassNode();
        sidecar.name = after.name + "$$NeoLiveMixin";
        sidecar.superName = "java/lang/Object";
        sidecar.version = after.version;
        sidecar.access = Opcodes.ACC_FINAL | Opcodes.ACC_SUPER | Opcodes.ACC_SYNTHETIC;

        Map<Signature, Moved> moved = new HashMap<>();
        for (MethodNode method : after.methods) {
            Signature signature = new Signature(method);
            if (existing.containsKey(signature)) continue;
            int disallowed = Opcodes.ACC_SYNCHRONIZED | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE;
            if ((method.access & Opcodes.ACC_PRIVATE) == 0 || (method.access & disallowed) != 0
                    || method.name.startsWith("<")) return null;
            String descriptor = method.desc;
            boolean receiver = (method.access & Opcodes.ACC_STATIC) == 0;
            if (receiver) {
                descriptor = "(L" + after.name + ";" + descriptor.substring(1);
            }
            String id = Long.toUnsignedString(NEXT_ID.incrementAndGet());
            moved.put(signature, new Moved("body" + id, descriptor, id, receiver));
            sidecar.methods.add(method);
        }
        for (MethodNode method : after.methods) {
            boolean movedBody = moved.containsKey(new Signature(method));
            if (!rewrite(method, after.name, sidecar.name, moved, movedBody)) return null;
        }
        Map<String, MethodHandle> fieldLinks = MixinFieldSidecar.fit(host, before, after, BOOTSTRAP, rollback);
        if (fieldLinks == null || (moved.isEmpty() && fieldLinks.isEmpty())) return null;
        after.methods.removeIf(method -> moved.containsKey(new Signature(method)));
        for (MethodNode method : sidecar.methods) {
            Moved entry = moved.get(new Signature(method));
            method.name = entry.name();
            method.desc = entry.descriptor();
            method.access = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC;
            if (entry.receiver()) {
                var check = new InsnList();
                check.add(new VarInsnNode(Opcodes.ALOAD, 0));
                check.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "java/util/Objects", "requireNonNull",
                        "(Ljava/lang/Object;)Ljava/lang/Object;", false));
                check.add(new InsnNode(Opcodes.POP));
                method.instructions.insert(check);
                method.maxStack = Math.max(1, method.maxStack);
            }
            // Parameter metadata came from the instance method's original descriptor.
            method.parameters = null;
            method.signature = null;
            method.visibleParameterAnnotations = null;
            method.invisibleParameterAnnotations = null;
            method.visibleAnnotableParameterCount = 0;
            method.invisibleAnnotableParameterCount = 0;
        }

        Map<String, MethodHandle> links = new HashMap<>(fieldLinks);
        if (!moved.isEmpty()) {
            MethodHandles.Lookup lookup = UnsafeAccess.trusted().in(host)
                    .defineHiddenClass(write(sidecar), false, MethodHandles.Lookup.ClassOption.NESTMATE);
            for (Moved entry : moved.values()) {
                MethodType type = MethodType.fromMethodDescriptorString(entry.descriptor(), host.getClassLoader());
                links.put(entry.id(), lookup.findStatic(lookup.lookupClass(), entry.name(), type));
            }
            TARGETS.get(lookup.lookupClass()).putAll(fieldLinks);
        }
        exposeTo(host.getModule(), instrumentation);
        byte[] fitted = write(after);
        TARGETS.get(host).putAll(links);
        return fitted;
    }

    private static boolean rewrite(MethodNode method, String owner, String sidecar, Map<Signature, Moved> moved,
                                   boolean movedBody) {
        for (var instruction : method.instructions.toArray()) {
            if (instruction instanceof MethodInsnNode call) {
                Moved entry = call.owner.equals(owner) ? moved.get(new Signature(call.name, call.desc)) : null;
                if (entry != null && movedBody) {
                    method.instructions.set(call, new MethodInsnNode(
                            Opcodes.INVOKESTATIC, sidecar, entry.name(), entry.descriptor(), false));
                } else if (entry != null) {
                    method.instructions.set(call, new InvokeDynamicInsnNode(
                            call.name, entry.descriptor(), BOOTSTRAP, entry.id()));
                } else if (movedBody && call.getOpcode() == Opcodes.INVOKESPECIAL && !call.name.equals("<init>")) {
                    // Super calls use the caller's class; a sidecar is not the target's subclass.
                    return false;
                }
            } else if (instruction instanceof InvokeDynamicInsnNode dynamic) {
                // A bootstrap in a moved method can depend on its original lookup class.
                if (movedBody || referencesMoved(dynamic.bsm, owner, moved)) return false;
                for (Object argument : dynamic.bsmArgs) {
                    if (referencesMoved(argument, owner, moved)) return false;
                }
            } else if (instruction instanceof LdcInsnNode constant
                    && (referencesMoved(constant.cst, owner, moved)
                            || (movedBody && (constant.cst instanceof ConstantDynamic
                                    || constant.cst instanceof Handle)))) {
                return false;
            }
        }
        return true;
    }

    private static boolean referencesMoved(Object value, String owner, Map<Signature, Moved> moved) {
        if (value instanceof Handle handle) {
            return handle.getOwner().equals(owner) && moved.containsKey(new Signature(handle.getName(), handle.getDesc()));
        }
        if (value instanceof ConstantDynamic dynamic) {
            if (referencesMoved(dynamic.getBootstrapMethod(), owner, moved)) return true;
            for (int index = 0; index < dynamic.getBootstrapMethodArgumentCount(); index++) {
                if (referencesMoved(dynamic.getBootstrapMethodArgument(index), owner, moved)) return true;
            }
        }
        return false;
    }

    private static void exposeTo(Module target, Instrumentation instrumentation) {
        Module bridge = MixinMethodSidecar.class.getModule();
        String packageName = MixinMethodSidecar.class.getPackageName();
        if (!target.canRead(bridge)) {
            instrumentation.redefineModule(target, Set.of(bridge), Map.of(), Map.of(), Set.of(), Map.of());
        }
        if (!bridge.isExported(packageName, target)) {
            instrumentation.redefineModule(bridge, Set.of(), Map.of(packageName, Set.of(target)),
                    Map.of(), Set.of(), Map.of());
        }
    }

    private static Map<Signature, Integer> methods(ClassNode node) {
        Map<Signature, Integer> methods = new HashMap<>();
        for (MethodNode method : node.methods) methods.put(new Signature(method), method.access);
        return methods;
    }

    private static ClassNode read(byte[] bytes, int flags) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, flags);
        return node;
    }

    private static byte[] write(ClassNode node) {
        ClassWriter writer = new ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }
}
