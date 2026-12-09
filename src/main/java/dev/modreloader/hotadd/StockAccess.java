package dev.modreloader.hotadd;

import dev.modreloader.ModReloader;
import dev.modreloader.inspect.AccessTransformerRules;
import dev.modreloader.inspect.ModInspection;
import dev.modreloader.reflect.JvmAccess;
import dev.modreloader.reflect.UnsafeAccess;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipFile;

/** Adapts a mod's direct access to supported members without changing Minecraft's class schema. */
public final class StockAccess {
    private record Member(String owner, String name, String descriptor) {}
    private record Operation(Member member, String callDescriptor, int opcode) {}

    private record Rules(Set<Member> members, Set<Member> finalWrites) {}
    private record Scope(Rules rules, Set<Operation> operations) {}

    private static final ConcurrentHashMap<Module, Scope> SCOPES = new ConcurrentHashMap<>();
    private static final Handle BOOTSTRAP = new Handle(Opcodes.H_INVOKESTATIC,
            Type.getInternalName(StockAccess.class), "link", MethodType.methodType(CallSite.class,
                    MethodHandles.Lookup.class, String.class, MethodType.class, String.class,
                    Class.class, int.class).descriptorString(), false);
    private static boolean installed;

    private StockAccess() {}

    public static boolean canAdapt(Path archive, ModInspection inspection) {
        return inspection.accessTransformers()
                && (onlyDatagen(archive) || (!inspection.mixins() && supports(archive))
                || LoadTimeAccess.supports(archive));
    }

    public static String loadedTarget(Path archive) {
        return LoadTimeAccess.loadedTarget(archive);
    }

    public static boolean supports(Path archive) {
        try {
            return !rules(archive).members().isEmpty();
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    static synchronized void install(Path archive, Module module, Rollback rollback) throws Exception {
        Rules rules = rules(archive);
        if (rules.members().isEmpty()) throw new IllegalArgumentException("No supported member access rules");
        Set<Operation> operations = new HashSet<>();
        try (var zip = new ZipFile(archive.toFile())) {
            for (var entry : zip.stream().filter(item -> item.getName().endsWith(".class")).toList()) {
                try (var stream = zip.getInputStream(entry)) {
                    byte[] bytes = stream.readNBytes(4 * 1024 * 1024 + 1);
                    if (bytes.length > 4 * 1024 * 1024) throw new IOException("Oversized class " + entry.getName());
                    operations.addAll(rewrite(new ClassReader(bytes), rules.members(), null).operations());
                }
            }
        }
        if (operations.isEmpty()) throw new IllegalArgumentException("No direct access matched the rules");

        // Verify descriptors against the actual runtime before the mod constructor runs.
        ClassLoader loader = module.getClassLoader();
        for (Operation operation : operations) {
            // FML rejects client classes on a dedicated server. A universal JAR may
            // still reference them in its client entry points. Validate these sites
            // on actual linkage, under the same member and final-write checks.
            if (net.neoforged.fml.loading.FMLEnvironment.dist == net.neoforged.api.distmarker.Dist.DEDICATED_SERVER
                    && operation.member().owner().startsWith("net/minecraft/client/")) continue;
            Class<?> owner = Class.forName(operation.member().owner().replace('/', '.'), false, loader);
            MethodType type = MethodType.fromMethodDescriptorString(operation.callDescriptor(), loader);
            resolveOperation(rules, operation, type, owner);
        }

        Scope scope = new Scope(rules, Set.copyOf(operations));
        if (!installed) {
            JvmAccess.get().addTransformer(new AccessTransformer());
            installed = true;
        }
        if (SCOPES.putIfAbsent(module, scope) != null) {
            throw new IllegalStateException("Member access already registered for " + module.getName());
        }
        rollback.add("stock member access", () -> SCOPES.remove(module, scope));
        ModReloader.LOGGER.info("[MCM8] Adapted {} direct member access operations for {} on stock Java",
                scope.operations().size(), module.getName());
    }

    public static CallSite link(MethodHandles.Lookup caller, String ignored, MethodType type, String name,
                                Class<?> owner, int opcode) throws ReflectiveOperationException {
        String descriptor = switch (opcode) {
            case Opcodes.GETFIELD, Opcodes.GETSTATIC, Opcodes.PUTFIELD, Opcodes.PUTSTATIC -> null;
            case Opcodes.INVOKESTATIC -> type.descriptorString();
            case Opcodes.INVOKEVIRTUAL, Opcodes.INVOKEINTERFACE -> type.dropParameterTypes(0, 1).descriptorString();
            default -> throw new BootstrapMethodError("Unsupported access opcode " + opcode);
        };
        Member member = new Member(Type.getInternalName(owner), name, descriptor);
        Scope allowed = SCOPES.get(caller.lookupClass().getModule());
        Operation operation = new Operation(member, type.descriptorString(), opcode);
        if (allowed == null || !allowed.operations().contains(operation)) {
            throw new BootstrapMethodError("No access-transformer rule for " + owner.getName() + "." + name);
        }
        return new ConstantCallSite(resolveOperation(allowed.rules(), operation, type, owner).asType(type));
    }

    private static MethodHandle resolveOperation(Rules rules, Operation operation, MethodType type, Class<?> owner)
            throws ReflectiveOperationException {
        Member member = operation.member();
        if (operation.opcode() == Opcodes.PUTFIELD || operation.opcode() == Opcodes.PUTSTATIC) {
            Field field = owner.getDeclaredField(member.name());
            if (Modifier.isFinal(field.getModifiers()) && !rules.finalWrites().contains(member)) {
                throw new IllegalArgumentException("Field write requires a final-removal rule: " + field);
            }
        }
        return resolve(type, member.name(), owner, operation.opcode());
    }

    static MethodHandle resolve(MethodType type, String name, Class<?> owner, int opcode)
            throws ReflectiveOperationException {
        var lookup = UnsafeAccess.trusted();
        return switch (opcode) {
            case Opcodes.GETSTATIC -> lookup.findStaticGetter(owner, name, type.returnType());
            case Opcodes.GETFIELD -> lookup.findGetter(owner, name, type.returnType());
            case Opcodes.PUTSTATIC -> {
                Field field = owner.getDeclaredField(name);
                if (Modifier.isFinal(field.getModifiers())) {
                    throw new IllegalAccessException("Cannot adapt writes to " + field);
                }
                yield lookup.findStaticSetter(owner, name, type.parameterType(0));
            }
            case Opcodes.PUTFIELD -> instanceSetter(lookup, owner, name, type.parameterType(1));
            case Opcodes.INVOKESTATIC -> lookup.findStatic(owner, name, type);
            case Opcodes.INVOKEVIRTUAL, Opcodes.INVOKEINTERFACE ->
                    lookup.findVirtual(owner, name, type.dropParameterTypes(0, 1));
            default -> throw new IllegalArgumentException("Unsupported access opcode " + opcode);
        };
    }

    private static MethodHandle instanceSetter(MethodHandles.Lookup lookup, Class<?> owner, String name,
                                               Class<?> fieldType) throws ReflectiveOperationException {
        Field field = owner.getDeclaredField(name);
        if (!Modifier.isFinal(field.getModifiers())) return lookup.findSetter(owner, name, fieldType);
        if (Modifier.isStatic(field.getModifiers()) || owner.isRecord() || owner.isHidden()
                || field.getType() != fieldType) {
            throw new IllegalAccessException("Cannot adapt writes to " + field);
        }
        // A public-f rule explicitly permits the write. Java 21 can supply a setter
        // for a regular instance field without changing its class file modifiers.
        try {
            var allowAccess = lookup.findVirtual(AccessibleObject.class, "setAccessible0",
                    MethodType.methodType(boolean.class, boolean.class));
            allowAccess.invoke(field, true);
            return lookup.unreflectSetter(field);
        } catch (ReflectiveOperationException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Cannot link a setter for " + field, failure);
        }
    }

    static boolean onlyDatagen(Path archive) {
        try {
            return AccessTransformerRules.read(archive).datagenOnly();
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    private static Rules rules(Path archive) throws IOException {
        var rules = AccessTransformerRules.read(archive).rules();
        Set<Member> members = new HashSet<>();
        Set<Member> finalWrites = new HashSet<>();
        for (var rule : rules) {
            if (AccessTransformerRules.isDatagenClass(rule.targetClass())) continue;
            if (rule.classLevel() || rule.member().equals("*") || rule.member().equals("<init>")
                    || !(rule.modifier().equals("public") || (!rule.method() && rule.modifier().equals("public-f")))) {
                return new Rules(Set.of(), Set.of());
            }
            var member = new Member(rule.targetClass().replace('.', '/'), rule.member(), rule.descriptor());
            members.add(member);
            if (rule.modifier().equals("public-f")) finalWrites.add(member);
        }
        return new Rules(Set.copyOf(members), Set.copyOf(finalWrites));
    }

    private record Rewrite(Set<Operation> operations, byte[] bytes) {}

    private static Rewrite rewrite(ClassReader reader, Set<Member> members, Set<Operation> allowed) {
        var node = new ClassNode();
        reader.accept(node, 0);
        Set<Operation> operations = new HashSet<>();
        for (var method : node.methods) {
            for (var instruction : method.instructions.toArray()) {
                Operation operation = null;
                if (instruction instanceof FieldInsnNode access) {
                    var member = new Member(access.owner, access.name, null);
                    if (members.contains(member)) {
                        int opcode = access.getOpcode();
                        String descriptor = switch (opcode) {
                            case Opcodes.GETFIELD -> "(L" + access.owner + ";)" + access.desc;
                            case Opcodes.GETSTATIC -> "()" + access.desc;
                            case Opcodes.PUTFIELD -> "(L" + access.owner + ";" + access.desc + ")V";
                            case Opcodes.PUTSTATIC -> "(" + access.desc + ")V";
                            default -> throw new IllegalArgumentException("Unsupported field opcode " + opcode);
                        };
                        operation = new Operation(member, descriptor, opcode);
                    }
                } else if (instruction instanceof MethodInsnNode call) {
                    var member = new Member(call.owner, call.name, call.desc);
                    if (members.contains(member)) {
                        int opcode = call.getOpcode();
                        if (opcode == Opcodes.INVOKESPECIAL) {
                            throw new IllegalArgumentException("Special invocation requires the original access transformer: " + member.name());
                        }
                        String descriptor = opcode == Opcodes.INVOKESTATIC ? call.desc
                                : "(L" + call.owner + ";" + call.desc.substring(1);
                        operation = new Operation(member, descriptor, opcode);
                    }
                } else if (instruction instanceof LdcInsnNode constant && referencesMember(constant.cst, members)) {
                    throw new IllegalArgumentException("Member handle requires the original access transformer");
                } else if (instruction instanceof InvokeDynamicInsnNode dynamic) {
                    if (referencesMember(dynamic.bsm, members)) throw new IllegalArgumentException("Unsupported bootstrap");
                    for (Object argument : dynamic.bsmArgs) {
                        if (referencesMember(argument, members)) throw new IllegalArgumentException("Unsupported bootstrap argument");
                    }
                }

                if (operation == null) continue;
                operations.add(operation);
                if (allowed != null) {
                    if (!allowed.contains(operation)) throw new IllegalStateException("New member access was not verified");
                    Member member = operation.member();
                    method.instructions.set(instruction, new InvokeDynamicInsnNode("mcm8$access",
                            operation.callDescriptor(), BOOTSTRAP, member.name(),
                            Type.getObjectType(member.owner()), operation.opcode()));
                }
            }
        }
        if (allowed == null || operations.isEmpty()) return new Rewrite(operations, null);
        var writer = new ClassWriter(reader, 0);
        node.accept(writer);
        return new Rewrite(operations, writer.toByteArray());
    }

    private static boolean referencesMember(Object constant, Set<Member> members) {
        if (constant instanceof Handle handle) {
            String descriptor = handle.getTag() <= Opcodes.H_PUTSTATIC ? null : handle.getDesc();
            return members.contains(new Member(handle.getOwner(), handle.getName(), descriptor));
        }
        if (constant instanceof ConstantDynamic dynamic) {
            if (referencesMember(dynamic.getBootstrapMethod(), members)) return true;
            for (int i = 0; i < dynamic.getBootstrapMethodArgumentCount(); i++) {
                if (referencesMember(dynamic.getBootstrapMethodArgument(i), members)) return true;
            }
        }
        return false;
    }

    private static final class AccessTransformer implements ClassFileTransformer {
        @Override
        public byte[] transform(Module module, ClassLoader loader, String className, Class<?> redefined,
                                ProtectionDomain protectionDomain, byte[] bytes) {
            if (module == null || redefined != null) return null;
            Scope scope = SCOPES.get(module);
            if (scope == null) return null;
            try {
                return rewrite(new ClassReader(bytes), scope.rules().members(), scope.operations()).bytes();
            } catch (RuntimeException failure) {
                ModReloader.LOGGER.error("[MCM8] Cannot adapt member access in {}", className, failure);
                return new byte[1];
            }
        }
    }
}
