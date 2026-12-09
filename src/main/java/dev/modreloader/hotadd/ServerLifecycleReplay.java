package dev.modreloader.hotadd;

import dev.modreloader.ModReloader;
import dev.modreloader.reflect.UnsafeAccess;
import net.neoforged.bus.EventBus;
import net.neoforged.bus.IWrapperListener;
import net.neoforged.bus.ListenerList;
import net.neoforged.bus.api.Event;
import net.neoforged.bus.api.EventListener;
import net.neoforged.bus.api.ICancellableEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.server.ServerLifecycleHooks;

import java.lang.invoke.MethodType;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Replays the server-level one-shot events a hot-added mod missed <em>only for
 * that mod's listeners</em>.
 *
 * <p>These are game-bus events, not mod-bus events: {@code container.acceptEvent}
 * cannot dispatch them, and posting them globally would run every loaded mod's
 * handler again (duplicate server setup). The listeners the add registered are
 * already known — {@link EventBusSnapshot#addedSince} diffs the bus around the
 * construct — so we can invoke exactly those for a synthetic event instance.
 *
 * <p>Why it matters: Xaero's World Map creates {@code WorldMap.serverPlayerTickHandler}
 * in {@code ServerStartingEvent}. Hot-adding it into a running world left that
 * field null and the next player tick threw (integrated server crash). Replaying
 * the event at the very end of a successful add (after registry/datapack stages)
 * initialises the mod's server side the same way startup would.
 *
 * <p>Replays the three startup phases only when a server is running. Listeners are
 * matched through the bus's own {@code ListenerList} for the event class (and its
 * supertypes), so a listener subscribed to a superclass still receives it.
 */
public final class ServerLifecycleReplay {
    private ServerLifecycleReplay() {
    }

    /** Replays the events for the listeners added since {@code snapshot}. */
    public static void replay(EventBusSnapshot.Snapshot snapshot) throws Throwable {
        if (snapshot == null) {
            return;
        }
        net.minecraft.server.MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null) {
            // Integrated servers do not always publish themselves through
            // ServerLifecycleHooks in dev; ask the client directly (reflection keeps
            // this class loadable on a dedicated server).
            server = singleplayerServer();
        }
        if (server == null) {
            // Title screen: the event fires normally when a world starts, and the
            // listener is already registered, so nothing to do.
            ModReloader.LOGGER.info(
                    "[ModReloader] no running server; server lifecycle replay skipped");
            return;
        }
        var activeServer = server;
        ServerThreadHop.call("server lifecycle replay", () -> {
            if (!(NeoForge.EVENT_BUS instanceof EventBus bus)) {
                throw new IllegalStateException("NeoForge's game bus cannot be used for lifecycle replay");
            }
            // Earlier phases may register handlers for the following phase.
            replayAdded(bus, new ServerAboutToStartEvent(activeServer), snapshot);
            replayAdded(bus, new ServerStartingEvent(activeServer), snapshot);
            replayAdded(bus, new ServerStartedEvent(activeServer), snapshot);
            return null;
        });
    }

    private static net.minecraft.server.MinecraftServer singleplayerServer() {
        try {
            Class<?> client = Class.forName("net.minecraft.client.Minecraft");
            Object instance = client.getMethod("getInstance").invoke(null);
            Object server = client.getMethod("getSingleplayerServer").invoke(instance);
            return server instanceof net.minecraft.server.MinecraftServer value ? value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    public static int replayAdded(EventBus bus, Event event, EventBusSnapshot.Snapshot snapshot) throws Throwable {
        Set<EventListener> added = Collections.newSetFromMap(new IdentityHashMap<>());
        added.addAll(EventBusSnapshot.addedSince(snapshot));
        return added.isEmpty() ? 0 : replayOne(bus, event, added);
    }

    static int replayOne(EventBus bus, Event event, Set<EventListener> newListeners) throws Throwable {
        var lookup = UnsafeAccess.trusted();
        var listForEvent = lookup.findVirtual(EventBus.class, "getListenerList",
                MethodType.methodType(ListenerList.class, Class.class));
        ListenerList list = (ListenerList) listForEvent.invoke(bus, event.getClass());
        Set<EventListener> newDispatchListeners = newListeners;
        if (!(event instanceof ICancellableEvent)) {
            // NeoForge caches unchecked delegates for non-cancellable events.
            newDispatchListeners = Collections.newSetFromMap(new IdentityHashMap<>());
            for (EventListener listener : newListeners) {
                newDispatchListeners.add(listener instanceof IWrapperListener wrapper
                        ? wrapper.getWithoutCheck() : listener);
            }
        }
        int invoked = 0;
        for (EventListener listener : list.getListeners()) {
            if (!newDispatchListeners.contains(listener)) continue;
            try {
                listener.invoke(event);
                invoked++;
            } catch (Throwable failure) {
                throw new IllegalStateException(event.getClass().getSimpleName() + " listener failed", failure);
            }
        }
        if (invoked > 0) {
            ModReloader.LOGGER.info("[MCM8] Replayed {} for {} new game-bus listener(s)",
                    event.getClass().getSimpleName(), invoked);
        }
        return invoked;
    }
}
