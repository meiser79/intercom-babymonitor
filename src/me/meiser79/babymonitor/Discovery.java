// SPDX-License-Identifier: Apache-2.0
package me.meiser79.babymonitor;

import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;

/**
 * The other kiosks' baby monitors on the network, by their kiosks' names, from the plugin's mDNS
 * announcement. Android up to 13 resolves one service at a time for each client, so they wait in a
 * queue, on a client of the plugin's own: Kiosk Satellite's resolves would otherwise refuse it. One
 * refused as busy anyway is asked again a second later, never at once.
 */
final class Discovery {
    interface Changed {
        void rooms();
    }

    private final NsdManager nsd;
    private final Changed changed;
    private final Rooms rooms = new Rooms();
    private final ArrayDeque<NsdServiceInfo> pending = new ArrayDeque<>();
    private boolean resolving;
    private NsdManager.DiscoveryListener listener;
    private final java.util.concurrent.ScheduledExecutorService later =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "babymonitor-resolve");
            t.setDaemon(true);
            return t;
        });
    /** This kiosk's own name: it does not listen to itself. */
    private volatile String own = "";

    Discovery(NsdManager nsd, Changed changed) {
        this.nsd = nsd;
        this.changed = changed;
    }

    void own(String name) {
        own = name;
        rooms.remove(name);
        changed.rooms();
    }

    List<String> rooms() {
        return rooms.names();
    }

    InetSocketAddress address(String room) {
        Rooms.Room r = rooms.get(room);
        return r == null ? null : r.address;
    }

    /** Whether the room's plugin is set to Encrypt, as its announcement says. */
    boolean tls(String room) {
        Rooms.Room r = rooms.get(room);
        return r != null && r.tls;
    }

    /** Whether the room comes through the gateway's relay, as its announcement says. */
    boolean relayed(String room) {
        Rooms.Room r = rooms.get(room);
        return r != null && r.relayed;
    }

    synchronized void start() {
        if (listener != null) return;
        listener = new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String type) {}
            @Override public void onDiscoveryStopped(String type) {}
            @Override public void onStartDiscoveryFailed(String type, int error) {}
            @Override public void onStopDiscoveryFailed(String type, int error) {}
            @Override public void onServiceFound(NsdServiceInfo info) {
                synchronized (Discovery.this) { pending.add(info); }
                next();
            }
            @Override public void onServiceLost(NsdServiceInfo info) {
                if (rooms.lost(info.getServiceName())) changed.rooms();
            }
        };
        try {
            nsd.discoverServices(BabyMonitorPlugin.SERVICE, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (RuntimeException e) {
            listener = null;
        }
    }

    synchronized void stop() {
        if (listener == null) return;
        try {
            nsd.stopServiceDiscovery(listener);
        } catch (RuntimeException ignored) {
            // Never started.
        }
        listener = null;
        pending.clear();
        rooms.clear();
        later.shutdownNow();
    }

    private void next() {
        NsdServiceInfo info;
        synchronized (this) {
            if (resolving || pending.isEmpty() || listener == null) return;
            resolving = true;
            info = pending.poll();
        }
        try {
            nsd.resolveService(info, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo i, int error) {
                    boolean busy = error == NsdManager.FAILURE_ALREADY_ACTIVE;
                    synchronized (Discovery.this) {
                        resolving = false;
                        // Busy with another resolve: this one again after the rest, a second later.
                        if (busy) pending.add(i);
                    }
                    if (!busy) next();
                    else try {
                        later.schedule(Discovery.this::next, 1, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (java.util.concurrent.RejectedExecutionException stopped) {
                        // Stopped meanwhile.
                    }
                }

                @Override public void onServiceResolved(NsdServiceInfo i) {
                    found(i);
                    synchronized (Discovery.this) { resolving = false; }
                    next();
                }
            });
        } catch (RuntimeException e) {
            synchronized (this) { resolving = false; }
        }
    }

    private void found(NsdServiceInfo i) {
        byte[] n = i.getAttributes().get("name");
        String name = n != null && n.length > 0 ? new String(n, StandardCharsets.UTF_8) : i.getServiceName();
        if (i.getHost() == null || name.equals(own)) return;
        synchronized (this) {
            if (listener == null) return;
            byte[] t = i.getAttributes().get("tls");
            byte[] r = i.getAttributes().get("relay");
            rooms.put(i.getServiceName(), name, new InetSocketAddress(i.getHost(), i.getPort()),
                t != null && "1".equals(new String(t, StandardCharsets.UTF_8)),
                r != null && "1".equals(new String(r, StandardCharsets.UTF_8)));
        }
        changed.rooms();
    }
}
