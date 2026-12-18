package com.demo.upimesh.service;

import com.demo.upimesh.model.MeshPacket;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A simulated phone in the mesh. Keeps only the IDs of packets it has handed off.
 *
 * In the real system, this state would be on a physical Android device,
 * with packets reconstructed from BLE advertisements.
 */
public class VirtualDevice {

    private final String deviceId;
    private final boolean hasInternet;
    private volatile List<String> neighbors = List.of();
    private final Set<String> seen = ConcurrentHashMap.newKeySet();
    private final Map<String, MeshPacket> heldPackets = new ConcurrentHashMap<>();

    public VirtualDevice(String deviceId, boolean hasInternet) {
        this.deviceId = deviceId;
        this.hasInternet = hasInternet;
    }

    public String getDeviceId() { return deviceId; }
    public boolean hasInternet() { return hasInternet; }

    public List<String> getNeighbors() { return neighbors; }
    void setNeighbors(List<String> ids) { neighbors = List.copyOf(ids); }

    private final Map<String, String> previousHop = new ConcurrentHashMap<>();

    public Set<String> seenPacketIds() { return Set.copyOf(seen); }

    boolean hold(MeshPacket packet, String from) {
        String id = packet.getPacketId();
        if (!seen.add(id)) return false;
        if (from != null) previousHop.put(id, from);
        heldPackets.put(id, packet);
        return true;
    }

    void release(String id) {
        heldPackets.remove(id);
        previousHop.remove(id);
    }

    List<String> candidates(String id) {
        String from = previousHop.get(id);
        return neighbors.stream().filter(peer -> !peer.equals(from)).toList();
    }

    public List<MeshPacket> forwardablePackets() {
        if (hasInternet) return List.of();
        return heldPackets.values().stream()
                .filter(p -> p.getTtl() > 0 && !candidates(p.getPacketId()).isEmpty()).toList();
    }

    public Collection<MeshPacket> getHeldPackets() {
        return heldPackets.values();
    }

    public int packetCount() {
        return heldPackets.size();
    }

    public void clear() {
        seen.clear();
        previousHop.clear();
        heldPackets.clear();
    }
}
