package dev.modreloader.hotadd;

import dev.modreloader.reflect.UnsafeAccess;
import net.neoforged.bus.EventBus;
import net.neoforged.bus.api.BusBuilder;
import net.neoforged.bus.api.Event;
import net.neoforged.bus.api.EventListener;
import net.neoforged.bus.api.EventPriority;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ServerLifecycleReplayTest {
    @Test
    void replaysOnlyTheNewListenersForTheEventInBusPriorityOrder() throws Throwable {
        EventBus bus = (EventBus) BusBuilder.builder().build();
        List<String> calls = new ArrayList<>();
        bus.addListener(Initialization.class, event -> calls.add("already active"));
        Consumer<Initialization> normal = event -> calls.add("normal");
        Consumer<Initialization> high = event -> calls.add("high");
        Consumer<OtherEvent> other = event -> calls.add("other");
        bus.addListener(Initialization.class, normal);
        bus.addListener(EventPriority.HIGH, Initialization.class, high);
        bus.addListener(OtherEvent.class, other);

        assertEquals(2, ServerLifecycleReplay.replayOne(bus, new Initialization(),
                Set.of(registered(bus, normal), registered(bus, high), registered(bus, other))));
        assertEquals(List.of("high", "normal"), calls);
    }

    @Test
    void reportsInitializationErrorsFromMatchedCallbacks() {
        EventBus bus = (EventBus) BusBuilder.builder().build();
        var cause = new IllegalArgumentException("configuration could not load");
        Consumer<Initialization> broken = event -> { throw cause; };
        bus.addListener(Initialization.class, broken);

        var failure = assertThrows(IllegalStateException.class,
                () -> ServerLifecycleReplay.replayOne(bus, new Initialization(), Set.of(registered(bus, broken))));
        assertSame(cause, failure.getCause());
    }

    private static EventListener registered(EventBus bus, Object consumer) {
        Map<Object, List<EventListener>> listeners = UnsafeAccess.get(bus, EventBus.class, "listeners");
        return listeners.get(consumer).getFirst();
    }

    static final class Initialization extends Event {}
    static final class OtherEvent extends Event {}
}
