package dev.modreloader.server;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** Resolve only the named public API signature; optional mods may also declare client-only methods. */
final class OptionalMapApi {
    static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name,false,OptionalMapApi.class.getClassLoader());
    }
    static MethodHandle method(Class<?> owner,String name,Class<?> result,Class<?>... args) throws ReflectiveOperationException {
        return MethodHandles.publicLookup().findVirtual(owner,name,MethodType.methodType(result,args));
    }
    static MethodHandle factory(Class<?> owner,String name,Class<?> result,Class<?>... args) throws ReflectiveOperationException {
        return MethodHandles.publicLookup().findStatic(owner,name,MethodType.methodType(result,args));
    }
    static MethodHandle constructor(Class<?> owner,Class<?>... args) throws ReflectiveOperationException {
        return MethodHandles.publicLookup().findConstructor(owner,MethodType.methodType(void.class,args));
    }
    private OptionalMapApi() {}
}
