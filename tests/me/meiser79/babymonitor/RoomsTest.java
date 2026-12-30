package me.meiser79.babymonitor;

import java.net.InetSocketAddress;

public final class RoomsTest {
    public static void main(String[] args) {
        Rooms rooms = new Rooms();
        InetSocketAddress home = new InetSocketAddress("192.168.1.12", 2360);
        InetSocketAddress gateway = new InetSocketAddress("192.168.1.2", 2331);

        // A phone at home, then through the gateway's relay under the same name: one room, where
        // the latest announcement says.
        rooms.put("Phone", "Phone", home, false, false);
        rooms.put("bm-1", "Phone", gateway, true, true);
        assert rooms.names().size() == 1;
        Rooms.Room r = rooms.get("phone");
        assert r.address.equals(gateway) && r.tls && r.relayed;

        // Its old announcement going leaves the room where it is now.
        assert rooms.lost("Phone");
        assert rooms.get("Phone").address.equals(gateway);

        // Back home, the phone's own announcement is the latest again.
        rooms.put("Phone", "Phone", home, false, false);
        assert rooms.get("Phone").address.equals(home) && !rooms.get("Phone").relayed;
        assert rooms.lost("bm-1") && rooms.get("Phone").address.equals(home);

        // An announcement unknown changes nothing; the last one going takes the room.
        assert !rooms.lost("other");
        assert rooms.lost("Phone") && rooms.get("Phone") == null && rooms.names().isEmpty();

        // This kiosk's own name is left out.
        rooms.put("Kitchen", "Kitchen", home, false, false);
        rooms.remove("kitchen");
        assert rooms.names().isEmpty();
        System.out.println("RoomsTest passed");
    }
}
