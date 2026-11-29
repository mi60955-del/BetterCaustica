package dev.comfyfluffy.caustica.client;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;

/**
 * Per-client-level snapshot maps. Values must not retain the level or the DH section strongly: DH
 * rebuilds and replaces its sections freely, and a snapshot that outlived its section would keep a
 * whole section's quad list alive for the rest of the session.
 */
final class DhSnapshotStore<T> {
    private record Entry<T>(WeakReference<Object> owner, T value) {
    }

    private final Map<Object, ConcurrentHashMap<Long, Entry<T>>> worlds = new WeakHashMap<>();

    private synchronized ConcurrentHashMap<Long, Entry<T>> world(Object level, boolean create) {
        if (level == null) {
            return null;
        }
        return create ? worlds.computeIfAbsent(level, key -> new ConcurrentHashMap<>()) : worlds.get(level);
    }

    T get(Object level, long pos) {
        var map = world(level, false);
        var entry = map == null ? null : map.get(pos);
        return entry == null ? null : entry.value;
    }

    void put(Object level, long pos, Object owner, T value) {
        world(level, true).put(pos, new Entry<>(new WeakReference<>(owner), value));
    }

    void remove(long pos, Object owner) {
        List<ConcurrentHashMap<Long, Entry<T>>> maps;
        synchronized (this) {
            maps = new ArrayList<>(worlds.values());
        }
        for (var map : maps) {
            var entry = map.get(pos);
            if (entry != null && entry.owner.get() == owner) {
                map.remove(pos, entry);
            }
        }
    }

    List<T> values(Object level, BiPredicate<Object, T> enabled) {
        var out = new ArrayList<T>();
        var map = world(level, false);
        if (map == null) {
            return out;
        }
        map.forEach((pos, entry) -> {
            var owner = entry.owner.get();
            if (owner == null) {
                map.remove(pos, entry); // the section is gone; nothing can ask for this snapshot again
            } else if (enabled.test(owner, entry.value)) {
                out.add(entry.value);
            }
        });
        return out;
    }

    int count(Object level) {
        var map = world(level, false);
        return map == null ? 0 : map.size();
    }

    synchronized void clear() {
        worlds.clear();
    }
}
