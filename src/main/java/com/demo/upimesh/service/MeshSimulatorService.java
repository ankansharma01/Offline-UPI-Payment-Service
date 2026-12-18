package com.demo.upimesh.service;

import com.demo.upimesh.model.MeshPacket;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Simulates per-hop handoffs to randomly selected nearby phones. */
@Service
public class MeshSimulatorService {

    private static final int FANOUT = 2;
    private static final int RANGE = 190;
    private final Map<String, VirtualDevice> devices = new LinkedHashMap<>();
    private static final long DELIVERY_WINDOW_MS = 30_000;
    private final LongSupplier now;
    private final Map<String, Long> deadlines = new HashMap<>();
    private final Map<String, Delivery> failures = new HashMap<>();
    private final Random random;
    private volatile Layout layout;
    private final Deque<GossipResult> history = new ArrayDeque<>();
    private int round;

    public MeshSimulatorService() {
        this(new Random());
    }

    public MeshSimulatorService(Random random) {
        this(random, System::currentTimeMillis);
    }

    public MeshSimulatorService(Random random, LongSupplier now) {
        this.now = now;
        this.random = random;
        addDevice("phone-alice", false);
        for (int i = 1; i <= 15; i++) addDevice("phone-stranger" + i, false);
        addDevice("phone-bridge", true);
        layout = scatter();
    }

    private void addDevice(String id, boolean online) {
        devices.put(id, new VirtualDevice(id, online));
    }

    public record Point(int x, int y) {}
    public record Layout(Map<String, Point> positions, int range) {}

    public Layout getLayout() {
        return layout;
    }

    // Generate a connected demo network with two choices even after excluding the previous hop.
    private Layout scatter() {
        var deviceIds = List.copyOf(devices.keySet());
        while (true) {
            Map<String, Point> positions = new LinkedHashMap<>();
            for (int attempt = 0; attempt < 1000 && positions.size() < devices.size(); attempt++) {
                Point p = new Point(40 + random.nextInt(501), 26 + random.nextInt(330));
                if (!overlaps(positions.values(), p)) {
                    positions.put(deviceIds.get(positions.size()), p);
                }
            }
            if (positions.size() != devices.size()) continue;
            for (VirtualDevice phone : devices.values()) {
                Point p = positions.get(phone.getDeviceId());
                phone.setNeighbors(positions.entrySet().stream()
                        .filter(e -> !e.getKey().equals(phone.getDeviceId()))
                        .filter(e -> Math.hypot(p.x() - e.getValue().x(), p.y() - e.getValue().y()) <= RANGE)
                        .map(Map.Entry::getKey).toList());
            }
            if (devices.get("phone-alice").getNeighbors().size() > 4) continue;
            if (devices.values().stream().anyMatch(d -> d.getNeighbors().size() < FANOUT + 1)) continue;
            Set<String> reached = new HashSet<>();
            Queue<String> queue = new ArrayDeque<>();
            queue.add("phone-alice");
            while (!queue.isEmpty()) {
                String id = queue.remove();
                if (reached.add(id)) queue.addAll(devices.get(id).getNeighbors());
            }
            if (reached.size() == devices.size()) return new Layout(Map.copyOf(positions), RANGE);
        }
    }

    private boolean overlaps(Collection<Point> existing, Point p) {
        return existing.stream().anyMatch(q ->
                Math.abs(p.x() - q.x()) < 58 && Math.abs(p.y() - q.y()) < 70);
    }

    public synchronized List<GossipResult> recentRounds() {
        return List.copyOf(history);
    }

    public Collection<VirtualDevice> getDevices() {
        return Collections.unmodifiableCollection(devices.values());
    }

    public VirtualDevice getDevice(String id) {
        return devices.get(id);
    }

    // Pay starts only this packet. Existing payments wait for the next timer tick.
    public synchronized GossipResult send(String senderDeviceId, MeshPacket packet, Consumer<BridgeUpload> onArrival) {
        VirtualDevice sender = devices.get(senderDeviceId);
        if (sender == null) throw new IllegalArgumentException("Unknown device: " + senderDeviceId);
        if (!sender.hold(packet, null)) throw new IllegalArgumentException("Packet already seen");
        if (sender.hasInternet()) onArrival.accept(new BridgeUpload(senderDeviceId, packet));
        else deadlines.put(packet.getPacketId(), now.getAsLong() + DELIVERY_WINDOW_MS);
        return runRound(packet.getPacketId(), onArrival);
    }

    public synchronized GossipResult gossipOnce(Consumer<BridgeUpload> onArrival) {
        return runRound(null, onArrival);
    }

    public record Delivery(long remainingMs, String reason) {}

    // A hop limit belongs to a copy. The delivery deadline belongs to the whole payment.
    private void expireUndelivered(long time) {
        deadlines.entrySet().removeIf(entry -> {
            if (time < entry.getValue()) return false;
            String id = entry.getKey();
            String reason = "DUPLICATES";
            for (VirtualDevice phone : devices.values()) {
                for (MeshPacket packet : phone.getHeldPackets()) {
                    if (!packet.getPacketId().equals(id)) continue;
                    if (packet.getTtl() > 0) reason = "TIMEOUT";
                    else if (!reason.equals("TIMEOUT")) reason = "TTL_EXPIRED";
                }
                phone.release(id);
            }
            failures.put(id, new Delivery(0, reason));
            return true;
        });
    }

    public synchronized Map<String, Delivery> deliveries() {
        long time = now.getAsLong();
        expireUndelivered(time);
        Map<String, Delivery> result = new HashMap<>(failures);
        deadlines.forEach((id, deadline) -> result.put(id, new Delivery(deadline - time, "PENDING")));
        return result;
    }

    public synchronized boolean canForward() {
        expireUndelivered(now.getAsLong());
        return devices.values().stream().anyMatch(d -> !d.forwardablePackets().isEmpty());
    }

    private record Transmission(VirtualDevice from, VirtualDevice to, MeshPacket packet) {}

    private GossipResult runRound(String onlyPacket, Consumer<BridgeUpload> onArrival) {
        expireUndelivered(now.getAsLong());
        // All decisions are local and complete before any receiver sees this round's traffic.
        List<Transmission> pending = new ArrayList<>();
        List<Emitter> emitters = new ArrayList<>();
        for (VirtualDevice src : devices.values()) {
            for (MeshPacket pkt : src.forwardablePackets()) {
                String id = pkt.getPacketId();
                if (onlyPacket != null && !onlyPacket.equals(id)) continue;
                List<String> peers = new ArrayList<>(src.candidates(id));
                Collections.shuffle(peers, random);
                emitters.add(new Emitter(src.getDeviceId(), id.substring(0, 8)));
                for (String peer : peers.subList(0, Math.min(FANOUT, peers.size()))) {
                    pending.add(new Transmission(src, devices.get(peer), pkt));
                }
                src.release(id);
            }
        }

        // Simulate different arrival times. Only the first arrival can trigger an upload.
        Collections.shuffle(pending, random);
        List<Transfer> routes = new ArrayList<>();
        for (Transmission tx : pending) {
            MeshPacket pkt = tx.packet();
            MeshPacket copy = new MeshPacket();
            copy.setPacketId(pkt.getPacketId());
            copy.setTtl(pkt.getTtl() - 1);
            copy.setCreatedAt(pkt.getCreatedAt());
            copy.setCiphertext(pkt.getCiphertext());
            String from = tx.from().getDeviceId();
            VirtualDevice dst = tx.to();
            boolean accepted = dst.hold(copy, from);
            routes.add(new Transfer(from, dst.getDeviceId(), pkt.getPacketId().substring(0, 8),
                    copy.getTtl(), !accepted));
            if (accepted && dst.hasInternet()) {
                deadlines.remove(copy.getPacketId());
                onArrival.accept(new BridgeUpload(dst.getDeviceId(), copy));
            }
        }
        GossipResult result = new GossipResult(++round, List.copyOf(emitters), routes.size(), snapshotMap(),
                List.copyOf(routes));
        history.addFirst(result);
        if (history.size() > 10) history.removeLast();
        return result;
    }

    public Map<String, Integer> snapshotMap() {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (VirtualDevice d : devices.values()) {
            m.put(d.getDeviceId(), d.packetCount());
        }
        return m;
    }

    /**
     * Returns all packets held by devices with internet — these are what would
     * be uploaded to the backend the moment they reach connectivity.
     */
    public List<BridgeUpload> collectBridgeUploads() {
        List<BridgeUpload> out = new ArrayList<>();
        for (VirtualDevice d : devices.values()) {
            if (!d.hasInternet()) continue;
            for (MeshPacket pkt : d.getHeldPackets()) {
                out.add(new BridgeUpload(d.getDeviceId(), pkt));
            }
        }
        return out;
    }

    public synchronized void resetMesh() {
        layout = scatter();
        round = 0;
        deadlines.clear();
        failures.clear();
        history.clear();
        devices.values().forEach(VirtualDevice::clear);
    }

    public record Emitter(String from, String packetId) {}
    public record Transfer(String from, String to, String packetId, int remainingTtl, boolean duplicate) {}
    public record GossipResult(int round, List<Emitter> emitters, int transfers, Map<String, Integer> deviceCounts,
                               List<Transfer> routes) {}
    public record BridgeUpload(String bridgeNodeId, MeshPacket packet) {}
}
