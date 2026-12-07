package dev.modreloader.hotadd;

import dev.modreloader.reflect.UnsafeAccess;
import net.neoforged.bus.ConsumerEventHandler;
import net.neoforged.bus.EventBus;
import net.neoforged.bus.IWrapperListener;
import net.neoforged.bus.ListenerList;
import net.neoforged.bus.api.EventListener;
import net.neoforged.bus.api.ICancellableEvent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.function.Predicate;

/** Keeps each gated NeoForge listener in its original dispatch slot and priority. */
final class ListenerGate {
    private final Set<EventListener> installed = Collections.newSetFromMap(new IdentityHashMap<>());
    private volatile boolean enabled = true;

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    int install(EventBus bus, Set<String> classNames, Predicate<Class<?>> eventSupported, boolean apply) {
        Map<Object, List<EventListener>> owners = UnsafeAccess.get(bus, EventBus.class, "listeners");
        Object cache = UnsafeAccess.get(bus, EventBus.class, "listenerLists");
        Map<Class<?>, ListenerList> lists = readListenerLists(cache);
        Map<EventListener, EventListener> replacements = new IdentityHashMap<>();
        Set<EventListener> alreadyGated = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Slot> slots = new ArrayList<>();

        owners.forEach((owner, listeners) -> {
            Class<?> ownerType = owner instanceof Class<?> type ? type : owner.getClass();
            if (!classNames.contains(ownerType.getName()) && !classNames.contains(ownerType.getNestHost().getName())) {
                return;
            }
            synchronized (listeners) {
                for (EventListener listener : listeners) {
                    if (installed.contains(listener)) {
                        alreadyGated.add(listener);
                        continue;
                    }
                    EventListener replacement = wrap(listener);
                    replacements.put(listener, replacement);
                    slots.add(new Slot(listeners, null, listener, replacement));
                }
            }
        });

        if (replacements.isEmpty()) {
            return alreadyGated.size();
        }
        Set<ListenerList> affectedLists = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<EventListener> found = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Map.Entry<Class<?>, ListenerList> entry : lists.entrySet()) {
            ListenerList list = entry.getValue();
            Semaphore lock = UnsafeAccess.get(list, ListenerList.class, "writeLock");
            List<List<EventListener>> priorities = UnsafeAccess.get(list, ListenerList.class, "priorities");
            lock.acquireUninterruptibly();
            try {
                for (List<EventListener> priority : priorities) {
                    for (EventListener original : priority) {
                        EventListener replacement = replacements.get(original);
                        if (replacement == null) {
                            continue;
                        }
                        if (!eventSupported.test(entry.getKey())) {
                            throw new IllegalStateException("Unsupported event: " + entry.getKey().getName());
                        }
                        found.add(original);
                        affectedLists.add(list);
                        slots.add(new Slot(priority, lock, original, replacement));
                    }
                }
            } finally {
                lock.release();
            }
        }
        if (found.size() != replacements.size()) {
            throw new IllegalStateException("Could not match every listener to a dispatch slot");
        }
        if (apply && !slots.isEmpty()) {
            apply(slots, affectedLists);
            installed.retainAll(alreadyGated);
            installed.addAll(replacements.values());
        }
        return replacements.size() + alreadyGated.size();
    }

    @SuppressWarnings("unchecked")
    private static Map<Class<?>, ListenerList> readListenerLists(Object cache) {
        try {
            MethodHandle readMap = UnsafeAccess.trusted().findVirtual(
                    cache.getClass(), "getReadMap", MethodType.methodType(Map.class));
            return (Map<Class<?>, ListenerList>) readMap.invoke(cache);
        } catch (Throwable failure) {
            throw new IllegalStateException("Could not read the NeoForge listener cache", failure);
        }
    }

    private static void apply(List<Slot> slots, Set<ListenerList> affectedLists) {
        MethodHandle invalidate;
        try {
            invalidate = UnsafeAccess.trusted().findVirtual(
                    ListenerList.class, "forceRebuild", MethodType.methodType(void.class));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Incompatible NeoForge listener cache", e);
        }

        int applied = 0;
        try {
            for (Slot slot : slots) {
                slot.replace(slot.original(), slot.replacement());
                applied++;
            }
            invalidate(affectedLists, invalidate);
        } catch (RuntimeException failure) {
            for (int index = applied - 1; index >= 0; index--) {
                Slot slot = slots.get(index);
                try {
                    slot.replace(slot.replacement(), slot.original());
                } catch (RuntimeException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
            }
            try {
                invalidate(affectedLists, invalidate);
            } catch (RuntimeException rollbackFailure) {
                failure.addSuppressed(rollbackFailure);
            }
            throw failure;
        }
    }

    private static void invalidate(Set<ListenerList> lists, MethodHandle method) {
        try {
            for (ListenerList list : lists) {
                method.invokeExact(list);
            }
        } catch (Throwable failure) {
            throw new IllegalStateException("Could not rebuild the NeoForge listener cache", failure);
        }
    }

    private record Slot(List<EventListener> listeners, Semaphore lock, EventListener original,
                        EventListener replacement) {
        void replace(EventListener from, EventListener to) {
            if (lock == null) {
                synchronized (listeners) {
                    replaceInList(from, to);
                }
            } else {
                lock.acquireUninterruptibly();
                try {
                    replaceInList(from, to);
                } finally {
                    lock.release();
                }
            }
        }

        private void replaceInList(EventListener from, EventListener to) {
            for (int index = 0; index < listeners.size(); index++) {
                if (listeners.get(index) == from) {
                    listeners.set(index, to);
                    return;
                }
            }
            throw new IllegalStateException("A listener changed during the switch");
        }
    }

    private EventListener wrap(EventListener original) {
        // The bus normally unwraps its listeners for non-cancellable events.
        EventListener unchecked = original instanceof IWrapperListener wrapper
                ? wrapper.getWithoutCheck() : original;
        return new ConsumerEventHandler(event -> {
            if (enabled) {
                EventListener delegate = event instanceof ICancellableEvent ? original : unchecked;
                delegate.invoke(event);
            }
        });
    }
}
