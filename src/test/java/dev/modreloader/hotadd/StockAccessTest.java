package dev.modreloader.hotadd;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;

import java.lang.invoke.MethodType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StockAccessTest {
    @Test
    void resolvesPrivateVirtualCallsAndReadsBackAnAdaptedInstanceField() throws Throwable {
        var owner = new Owner("before");
        var setter = StockAccess.resolve(MethodType.methodType(void.class, Owner.class, String.class),
                "value", Owner.class, Opcodes.PUTFIELD);
        var getter = StockAccess.resolve(MethodType.methodType(String.class, Owner.class),
                "value", Owner.class, Opcodes.GETFIELD);
        var call = StockAccess.resolve(MethodType.methodType(String.class, Owner.class, String.class),
                "withSuffix", Owner.class, Opcodes.INVOKEVIRTUAL);

        setter.invokeExact(owner, "after");
        assertEquals("after", (String) getter.invokeExact(owner));
        assertEquals("after!", (String) call.invokeExact(owner, "!"));
    }

    @Test
    void rejectsStaticFinalFieldWrites() {
        assertThrows(IllegalAccessException.class, () ->
                StockAccess.resolve(MethodType.methodType(void.class, Object.class),
                        "CONSTANT", Owner.class, Opcodes.PUTSTATIC));
    }

    private static final class Owner {
        private static final Object CONSTANT = new Object();
        private final String value;

        private Owner(String value) {
            this.value = value;
        }

        private String withSuffix(String suffix) {
            return value + suffix;
        }
    }
}
