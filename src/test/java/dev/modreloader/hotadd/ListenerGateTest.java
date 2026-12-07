package dev.modreloader.hotadd;

import net.neoforged.bus.EventBus;
import net.neoforged.bus.api.BusBuilder;
import net.neoforged.bus.api.Event;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.ICancellableEvent;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class ListenerGateTest {
    @Test
    void pausesAndResumesAClientTickHandlerWithoutChangingPriorityOrRepeatingRegistration() {
        EventBus bus = (EventBus) BusBuilder.builder().allowPerPhasePost().build();
        List<String> calls = new ArrayList<>();
        bus.addListener(EventPriority.HIGH, ClientTickEvent.Post.class, event -> calls.add("high"));
        bus.addListener(ClientTickEvent.Post.class, event -> calls.add("before"));
        TickSubscriber subscriber = new TickSubscriber(calls);
        bus.register(subscriber);
        bus.addListener(ClientTickEvent.Post.class, event -> calls.add("after"));
        assertTick(bus, calls, "high", "before", "target", "after");

        ListenerGate gate = new ListenerGate();
        Set<String> owners = Set.of(TickSubscriber.class.getName());
        assertEquals(1, gate.install(bus, owners, type -> type == ClientTickEvent.Post.class, false));
        gate.setEnabled(false);
        assertTick(bus, calls, "high", "before", "target", "after");

        for (int cycle = 0; cycle < 3; cycle++) {
            assertEquals(1, gate.install(bus, owners, type -> type == ClientTickEvent.Post.class, true));
            gate.setEnabled(false);
            assertTick(bus, calls, "high", "before", "after");
            bus.post(EventPriority.NORMAL, new ClientTickEvent.Post());
            assertEquals(List.of("before", "after"), calls);
            calls.clear();

            gate.setEnabled(true);
            assertTick(bus, calls, "high", "before", "target", "after");
        }

        bus.unregister(subscriber);
        assertTick(bus, calls, "high", "before", "after");
    }

    @Test
    void rejectsAnUnsupportedEventWithoutChangingAnyDispatchSlots() {
        EventBus bus = (EventBus) BusBuilder.builder().build();
        MixedSubscriber subscriber = new MixedSubscriber();
        bus.register(subscriber);
        ListenerGate gate = new ListenerGate();

        assertThrows(IllegalStateException.class, () -> gate.install(bus,
                Set.of(MixedSubscriber.class.getName()), type -> type == ClientTickEvent.Post.class, true));

        gate.setEnabled(false);
        bus.post(new ClientTickEvent.Post());
        bus.post(new CancelEvent());
        assertEquals(2, subscriber.calls);
    }

    @Test
    void preservesCancellationSemanticsWhenResumed() {
        EventBus bus = (EventBus) BusBuilder.builder().build();
        MixedSubscriber subscriber = new MixedSubscriber();
        bus.register(subscriber);
        ListenerGate gate = new ListenerGate();
        assertEquals(2, gate.install(bus, Set.of(MixedSubscriber.class.getName()), type -> true, true));

        CancelEvent canceled = new CancelEvent();
        canceled.setCanceled(true);
        bus.post(canceled);
        assertEquals(0, subscriber.calls);
        gate.setEnabled(false);
        bus.post(new CancelEvent());
        assertEquals(0, subscriber.calls);
        gate.setEnabled(true);
        bus.post(new CancelEvent());
        assertEquals(1, subscriber.calls);
    }

    private static void assertTick(EventBus bus, List<String> calls, String... expected) {
        bus.post(new ClientTickEvent.Post());
        assertEquals(List.of(expected), calls);
        calls.clear();
    }

    public static final class TickSubscriber {
        private final List<String> calls;

        public TickSubscriber(List<String> calls) {
            this.calls = calls;
        }

        @SubscribeEvent
        public void tick(ClientTickEvent.Post event) {
            calls.add("target");
        }
    }

    public static final class MixedSubscriber {
        private int calls;

        @SubscribeEvent
        public void tick(ClientTickEvent.Post event) {
            calls++;
        }

        @SubscribeEvent
        public void cancellable(CancelEvent event) {
            calls++;
        }
    }

    public static final class CancelEvent extends Event implements ICancellableEvent {}
}
