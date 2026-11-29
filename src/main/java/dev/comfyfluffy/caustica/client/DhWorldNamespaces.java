package dev.comfyfluffy.caustica.client;

import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Dimension namespaces for captured snapshots.
 *
 * <p>DH reuses LOD section owners after Minecraft replaces the ClientLevel on a dimension round trip,
 * and several dimensions of one save are loaded at once. Keying snapshots by the level object alone
 * would either leak a level per round trip or let an overworld section publish into the nether's map;
 * a namespace per (connection, dimension) keeps both apart, while the level identity stays weak.
 */
final class DhWorldNamespaces {
    private Object connection;
    private final Map<Object, Object> dimensions = new HashMap<>();
    private final Map<Object, Object> knownLevels = new WeakHashMap<>();

    private void connection(Object value) {
        if (connection != value) {
            connection = value;
            dimensions.clear();
            knownLevels.clear();
        }
    }

    synchronized Object current(Object session, Object level, Object dimension) {
        connection(session);
        if (session == null || level == null) {
            return null;
        }
        Object namespace = dimensions.computeIfAbsent(dimension, key -> new Object());
        knownLevels.put(level, namespace);
        return namespace;
    }

    synchronized Object captured(Object session, Object level) {
        connection(session);
        return session == null ? null : knownLevels.get(level);
    }

    synchronized void clear() {
        connection = null;
        dimensions.clear();
        knownLevels.clear();
    }
}
