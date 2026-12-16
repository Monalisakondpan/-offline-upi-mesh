package com.demo.upimesh.mesh.sim;

import com.demo.upimesh.mesh.phone.MeshPacket;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A simulated phone: the packets it carries, and whether it has internet. */
public class VirtualDevice {

    private final String deviceId;
    private final boolean hasInternet;
    private final Map<String, MeshPacket> held = new ConcurrentHashMap<>();

    public VirtualDevice(String deviceId, boolean hasInternet) {
        this.deviceId = deviceId;
        this.hasInternet = hasInternet;
    }

    public String deviceId() { return deviceId; }
    public boolean hasInternet() { return hasInternet; }
    public Collection<MeshPacket> packets() { return held.values(); }
    public boolean holds(String packetId) { return held.containsKey(packetId); }
    public int packetCount() { return held.size(); }
    public void hold(MeshPacket packet) { held.putIfAbsent(packet.packetId(), packet); }
    public void clear() { held.clear(); }
}
