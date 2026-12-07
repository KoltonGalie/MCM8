package dev.modreloader.hotadd;

import dev.modreloader.ModReloader;
import dev.modreloader.inspect.AccessTransformerRules;
import dev.modreloader.reflect.JvmAccess;
import dev.modreloader.reflect.UnsafeAccess;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;

import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipFile;

/** Rewrites direct reads widened by public-field access transformers without changing the target class. */
public final class StockFieldAccess {
    private record Field(String owner, String name) {}

    private static final ConcurrentHashMap<Module, Set<Field>> SCOPES = new ConcurrentHashMap<>();
    private static final Handle BOOTSTRAP = new Handle(Opcodes.H_INVOKESTATIC,
            Type.getInternalName(StockFieldAccess.class), "getter", MethodType.methodType(CallSite.class,
                    MethodHandles.Lookup.class, String.class, MethodType.class, String.class,
                    Class.class).descriptorString(), false);
    private static boolean installed;

    private StockFieldAccess() {}

    public static boolean supports(Path archive) {
        try {
            return !fields(archive).isEmpty();
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    static synchronized void install(Path archive, Module module, Rollback rollback) throws Exception {
        Set<Field> fields = fields(archive);
        if (fields.isEmpty()) throw new IllegalArgumentException("No supported public-field access rules");
        int reads = 0;
        try (var zip = new ZipFile(archive.toFile())) {
            for (var entry : zip.stream().filter(item -> item.getName().endsWith(".class")).toList()) {
                try (var stream = zip.getInputStream(entry)) {
                    byte[] bytes = stream.readNBytes(4 * 1024 * 1024 + 1);
                    if (bytes.length > 4 * 1024 * 1024) throw new IOException("Oversized class " + entry.getName());
                    reads += rewrite(new ClassReader(bytes), fields, false).reads();
                }
            }
        }
        if (reads == 0) throw new IllegalArgumentException("No direct reads matched the public-field access rules");
        if (!installed) {
            JvmAccess.get().addTransformer(new ReadTransformer());
            installed = true;
        }
        if (SCOPES.putIfAbsent(module, fields) != null) {
            throw new IllegalStateException("Field access already registered for " + module.getName());
        }
        rollback.add("stock field access", () -> SCOPES.remove(module, fields));
        ModReloader.LOGGER.info("[MCM8] Enabled {} direct field reads for {} on stock Java", reads, module.getName());
    }

    public static CallSite getter(MethodHandles.Lookup caller, String ignored, MethodType type, String field,
                                  Class<?> owner) throws ReflectiveOperationException {
        Set<Field> allowed = SCOPES.get(caller.lookupClass().getModule());
        if (allowed == null || !allowed.contains(new Field(Type.getInternalName(owner), field))) {
            throw new BootstrapMethodError("No access-transformer rule for " + owner.getName() + "." + field);
        }
        var lookup = UnsafeAccess.trusted();
        Class<?> fieldType = type.returnType();
        var handle = type.parameterCount() == 0 ? lookup.findStaticGetter(owner, field, fieldType)
                : lookup.findGetter(owner, field, fieldType);
        return new ConstantCallSite(handle.asType(type));
    }

    private static Set<Field> fields(Path archive) throws IOException {
        var rules = AccessTransformerRules.read(archive).rules();
        if (rules.stream().anyMatch(rule -> !rule.modifier().equals("public") || rule.classLevel()
                || rule.method() || rule.member().equals("*"))) return Set.of();
        Set<Field> result = new HashSet<>();
        for (var rule : rules) result.add(new Field(rule.targetClass().replace('.', '/'), rule.member()));
        return Set.copyOf(result);
    }

    private record Rewrite(int reads, byte[] bytes) {}

    private static Rewrite rewrite(ClassReader reader, Set<Field> fields, boolean apply) {
        var node = new ClassNode();
        reader.accept(node, 0);
        int reads = 0;
        for (var method : node.methods) {
            for (var instruction : method.instructions.toArray()) {
                if (instruction instanceof FieldInsnNode access && fields.contains(new Field(access.owner, access.name))) {
                    int opcode = access.getOpcode();
                    if (opcode != Opcodes.GETFIELD && opcode != Opcodes.GETSTATIC) {
                        throw new IllegalArgumentException("Field write needs enhanced access transformation: " + access.name);
                    }
                    reads++;
                    if (apply) {
                        String descriptor = (opcode == Opcodes.GETFIELD ? "(L" + access.owner + ";)" : "()") + access.desc;
                        method.instructions.set(access, new InvokeDynamicInsnNode("mcm8$get", descriptor, BOOTSTRAP,
                                access.name, Type.getObjectType(access.owner)));
                    }
                } else if (instruction instanceof LdcInsnNode constant && referencesField(constant.cst, fields)) {
                    throw new IllegalArgumentException("Field handle needs enhanced access transformation");
                } else if (instruction instanceof InvokeDynamicInsnNode dynamic) {
                    if (referencesField(dynamic.bsm, fields)) throw new IllegalArgumentException("Unsupported field bootstrap");
                    for (Object argument : dynamic.bsmArgs) {
                        if (referencesField(argument, fields)) throw new IllegalArgumentException("Unsupported field bootstrap argument");
                    }
                }
            }
        }
        if (!apply || reads == 0) return new Rewrite(reads, null);
        var writer = new ClassWriter(reader, 0);
        node.accept(writer);
        return new Rewrite(reads, writer.toByteArray());
    }

    private static boolean referencesField(Object constant, Set<Field> fields) {
        if (constant instanceof Handle handle) return fields.contains(new Field(handle.getOwner(), handle.getName()));
        if (constant instanceof org.objectweb.asm.ConstantDynamic dynamic) {
            if (referencesField(dynamic.getBootstrapMethod(), fields)) return true;
            for (int i = 0; i < dynamic.getBootstrapMethodArgumentCount(); i++) {
                if (referencesField(dynamic.getBootstrapMethodArgument(i), fields)) return true;
            }
        }
        return false;
    }

    private static final class ReadTransformer implements ClassFileTransformer {
        @Override
        public byte[] transform(Module module, ClassLoader loader, String className, Class<?> redefined,
                                ProtectionDomain protectionDomain, byte[] bytes) {
            if (module == null || redefined != null) return null;
            Set<Field> fields = SCOPES.get(module);
            if (fields == null) return null;
            try {
                return rewrite(new ClassReader(bytes), fields, true).bytes();
            } catch (RuntimeException failure) {
                ModReloader.LOGGER.error("[MCM8] Cannot adapt field accesses in {}", className, failure);
                return new byte[1];
            }
        }
    }
}
