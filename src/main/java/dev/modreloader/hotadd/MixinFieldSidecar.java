package dev.modreloader.hotadd;

import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/** Stores eligible new instance fields without changing the target class's JVM schema. */
final class MixinFieldSidecar {
    private static final AtomicLong NEXT_ID = new AtomicLong();
    private static final ClassValue<Map<Field, Slot>> STORAGE = new ClassValue<>() {
        @Override
        protected Map<Field, Slot> computeValue(Class<?> host) {
            return new ConcurrentHashMap<>();
        }
    };

    private record Field(String name, String desc) {
        Field(FieldNode node) {
            this(node.name, node.desc);
        }
    }

    private record Slot(String id, PrimitiveValues values) {
        Slot(Field field) {
            this("field" + NEXT_ID.incrementAndGet(), new PrimitiveValues(defaultValue(field.desc())));
        }
    }

    private MixinFieldSidecar() {}

    static Map<String, MethodHandle> fit(Class<?> host, ClassNode before, ClassNode after, Handle bootstrap,
                                         Rollback rollback)
            throws ReflectiveOperationException {
        Map<Field, Integer> existing = fields(before);
        Map<Field, Integer> mixed = fields(after);
        if (!mixed.entrySet().containsAll(existing.entrySet())) return null;

        Map<Field, Slot> moved = new HashMap<>();
        for (FieldNode field : after.fields) {
            var key = new Field(field);
            if (existing.containsKey(key)) continue;
            int sort = Type.getType(field.desc).getSort();
            if ((field.access & Opcodes.ACC_PRIVATE) == 0
                    || (field.access & (Opcodes.ACC_FINAL | Opcodes.ACC_STATIC)) != 0
                    || sort < Type.BOOLEAN || sort > Type.DOUBLE
                    || java.io.Serializable.class.isAssignableFrom(host)) {
                return null;
            }
            Map<Field, Slot> hostSlots = STORAGE.get(host);
            moved.put(key, hostSlots.computeIfAbsent(key, newField -> {
                var slot = new Slot(newField);
                rollback.add("private field storage for " + host.getName() + "." + newField.name(), () -> {
                    hostSlots.remove(newField, slot);
                    slot.values().clear();
                });
                return slot;
            }));
        }
        if (moved.isEmpty()) return Map.of();
        for (MethodNode method : after.methods) {
            if (!rewrite(method, after.name, moved, bootstrap)) return null;
        }
        after.fields.removeIf(field -> moved.containsKey(new Field(field)));

        var lookup = MethodHandles.lookup();
        var getter = lookup.findVirtual(PrimitiveValues.class, "get", MethodType.methodType(Object.class, Object.class));
        var setter = lookup.findVirtual(PrimitiveValues.class, "put", MethodType.methodType(void.class, Object.class, Object.class));
        Map<String, MethodHandle> links = new HashMap<>();
        for (var entry : moved.entrySet()) {
            Slot slot = entry.getValue();
            Class<?> valueType = MethodType.fromMethodDescriptorString("()" + entry.getKey().desc(),
                    host.getClassLoader()).returnType();
            links.put(slot.id() + "get", getter.bindTo(slot.values()).asType(MethodType.methodType(valueType, host)));
            links.put(slot.id() + "put", setter.bindTo(slot.values()).asType(MethodType.methodType(void.class, host, valueType)));
        }
        return links;
    }

    private static boolean rewrite(MethodNode method, String owner, Map<Field, Slot> moved, Handle bootstrap) {
        for (var instruction : method.instructions.toArray()) {
            if (instruction instanceof FieldInsnNode field && owner.equals(field.owner)) {
                Slot slot = moved.get(new Field(field.name, field.desc));
                if (slot == null) continue;
                if (method.name.startsWith("<")) return false;
                boolean read = field.getOpcode() == Opcodes.GETFIELD;
                if (!read && field.getOpcode() != Opcodes.PUTFIELD) return false;
                String receiver = "(L" + owner + ";";
                String descriptor = read ? receiver + ")" + field.desc : receiver + field.desc + ")V";
                method.instructions.set(field, new InvokeDynamicInsnNode("mcm8$field",
                        descriptor, bootstrap, slot.id() + (read ? "get" : "put")));
            } else if (instruction instanceof InvokeDynamicInsnNode dynamic) {
                if (referencesField(dynamic.bsm, owner, moved)) return false;
                for (Object argument : dynamic.bsmArgs) {
                    if (referencesField(argument, owner, moved)) return false;
                }
            } else if (instruction instanceof LdcInsnNode constant && referencesField(constant.cst, owner, moved)) {
                return false;
            }
        }
        return true;
    }

    private static boolean referencesField(Object value, String owner, Map<Field, Slot> moved) {
        if (value instanceof Handle handle) {
            return handle.getTag() <= Opcodes.H_PUTSTATIC && owner.equals(handle.getOwner())
                    && moved.containsKey(new Field(handle.getName(), handle.getDesc()));
        }
        if (value instanceof ConstantDynamic dynamic) {
            if (referencesField(dynamic.getBootstrapMethod(), owner, moved)) return true;
            for (int i = 0; i < dynamic.getBootstrapMethodArgumentCount(); i++) {
                if (referencesField(dynamic.getBootstrapMethodArgument(i), owner, moved)) return true;
            }
        }
        return false;
    }

    private static Map<Field, Integer> fields(ClassNode node) {
        return node.fields.stream().collect(Collectors.toMap(Field::new, field -> field.access));
    }

    private static Object defaultValue(String descriptor) {
        return switch (descriptor) {
            case "Z" -> false;
            case "B" -> (byte) 0;
            case "C" -> (char) 0;
            case "S" -> (short) 0;
            case "I" -> 0;
            case "J" -> 0L;
            case "F" -> 0F;
            case "D" -> 0D;
            default -> throw new IllegalArgumentException("Unsupported field type " + descriptor);
        };
    }

    private static final class PrimitiveValues {
        private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
        private final Map<Receiver, Object> values = new HashMap<>();
        private final Object defaultValue;

        PrimitiveValues(Object defaultValue) {
            this.defaultValue = defaultValue;
        }

        synchronized Object get(Object receiver) {
            clearCollected();
            Object value = values.getOrDefault(new Receiver(receiver, null), defaultValue);
            Reference.reachabilityFence(receiver);
            return value;
        }

        synchronized void put(Object receiver, Object value) {
            clearCollected();
            values.put(new Receiver(receiver, collected), value);
            Reference.reachabilityFence(receiver);
        }

        private void clearCollected() {
            for (var key = collected.poll(); key != null; key = collected.poll()) values.remove(key);
        }

        synchronized void clear() {
            values.clear();
        }
    }

    private static final class Receiver extends WeakReference<Object> {
        private final int hash;

        Receiver(Object receiver, ReferenceQueue<Object> queue) {
            super(Objects.requireNonNull(receiver), queue);
            hash = System.identityHashCode(receiver);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            Object receiver = get();
            return this == other || (receiver != null && other instanceof Receiver key && receiver == key.get());
        }
    }
}
