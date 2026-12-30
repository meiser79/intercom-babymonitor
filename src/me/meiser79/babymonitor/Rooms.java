package me.meiser79.babymonitor;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The rooms found over mDNS, by their announcements. One room can have two at once: a phone that
 * leaves the home network for the mobile one is announced by the Intercom Gateway's relay under
 * the same name before its own announcement has gone. The room is where its latest announcement
 * says, and an announcement that goes takes only itself.
 */
final class Rooms {
    static final class Room {
        final String name;
        final InetSocketAddress address;
        final boolean tls;
        final boolean relayed;
        final long seq;

        Room(String name, InetSocketAddress address, boolean tls, boolean relayed, long seq) {
            this.name = name;
            this.address = address;
            this.tls = tls;
            this.relayed = relayed;
            this.seq = seq;
        }
    }

    /** By the mDNS service name, which Android may have made unique. */
    private final Map<String, Room> byService = new HashMap<>();
    private long seq;

    synchronized void put(String service, String name, InetSocketAddress address, boolean tls, boolean relayed) {
        byService.put(service, new Room(name, address, tls, relayed, ++seq));
    }

    /** The announcement went; true when that changed a room. */
    synchronized boolean lost(String service) {
        return byService.remove(service) != null;
    }

    /** Forgets the rooms of this name, this kiosk's own. */
    synchronized void remove(String name) {
        byService.values().removeIf(r -> r.name.equalsIgnoreCase(name));
    }

    synchronized void clear() {
        byService.clear();
    }

    synchronized List<String> names() {
        TreeSet<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (Room r : byService.values()) names.add(r.name);
        return new ArrayList<>(names);
    }

    /** The room by its latest announcement, or null. */
    synchronized Room get(String name) {
        Room best = null;
        for (Room r : byService.values())
            if (r.name.equalsIgnoreCase(name) && (best == null || r.seq > best.seq)) best = r;
        return best;
    }
}
