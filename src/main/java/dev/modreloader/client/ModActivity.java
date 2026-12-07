package dev.modreloader.client;

import net.minecraft.network.chat.Component;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;

/** Recent actions from the menu and its command fallbacks. */
final class ModActivity {
    record Entry(long id, String time, String action, Component message, boolean failed) {}

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final Deque<Entry> RECENT = new ArrayDeque<>();
    private static long sequence;

    private ModActivity() {}

    static synchronized void add(String action, Component message, boolean failed) {
        RECENT.addFirst(new Entry(++sequence, LocalTime.now().format(TIME), action, message.copy(), failed));
        if (RECENT.size() > 50) RECENT.removeLast();
    }

    static synchronized List<Entry> entries() {
        return List.copyOf(RECENT);
    }

    static Consumer<Component> forward(String action, boolean failed, Consumer<Component> next) {
        return message -> {
            add(action, message, failed);
            next.accept(message);
        };
    }
}
