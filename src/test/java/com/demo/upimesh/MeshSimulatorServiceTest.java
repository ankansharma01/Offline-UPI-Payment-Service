package com.demo.upimesh;

import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.service.MeshSimulatorService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class MeshSimulatorServiceTest {
    private final AtomicLong clock = new AtomicLong();
    private final MeshSimulatorService mesh = new MeshSimulatorService(new Random(7), clock::get);
    private final ArrayList<MeshSimulatorService.BridgeUpload> arrivals = new ArrayList<>();

    private MeshSimulatorService.GossipResult pay(String id, int ttl) {
        MeshPacket packet = new MeshPacket();
        packet.setPacketId(id);
        packet.setCiphertext("demo");
        packet.setTtl(ttl);
        return mesh.send("phone-alice", packet, arrivals::add);
    }

    @Test
    void neighborsMatchDistanceAfterEveryReset() {
        for (int run = 0; run < 50; run++) {
            mesh.resetMesh();
            var layout = mesh.getLayout();
            for (var device : mesh.getDevices()) {
                var p = layout.positions().get(device.getDeviceId());
                assertTrue(device.getNeighbors().size() >= 3);
                if (device.getDeviceId().equals("phone-alice")) assertTrue(device.getNeighbors().size() <= 4);
                layout.positions().forEach((id, q) -> assertEquals(
                        !id.equals(device.getDeviceId()) && Math.hypot(p.x()-q.x(), p.y()-q.y()) <= layout.range(),
                        device.getNeighbors().contains(id)));
            }
        }
    }

    @Test
    void independentRelaysSendTwiceAndOnlyFirstArrivalsAreKept() {
        boolean sharedRelay = false, sharedBridge = false, laterBridge = false, afterUpload = false;
        for (int run = 0; run < 100; run++) {
            mesh.resetMesh();
            arrivals.clear();
            Set<String> seen = new HashSet<>(Set.of("phone-alice"));
            Set<String> holders = new HashSet<>(seen);
            var previousHop = new HashMap<String, String>();
            var result = pay("12345678-demo", 5);
            for (int hop = 1; hop <= 5; hop++) {
                boolean alreadyUploaded = seen.contains("phone-bridge");
                if (alreadyUploaded) afterUpload = true;
                Set<String> senders = new HashSet<>(holders);
                senders.remove("phone-bridge");
                assertEquals(senders, result.emitters().stream()
                        .map(MeshSimulatorService.Emitter::from).collect(Collectors.toSet()));
                assertEquals(senders.size() * 2, result.transfers());
                holders.removeAll(senders);
                var targets = new HashMap<String, Set<String>>();
                Set<String> receivedThisRound = new HashSet<>();
                for (var route : result.routes()) {
                    assertTrue(senders.contains(route.from()));
                    assertTrue(targets.computeIfAbsent(route.from(), k -> new HashSet<>()).add(route.to()));
                    assertNotEquals(previousHop.get(route.from()), route.to());
                    assertTrue(mesh.getDevice(route.from()).getNeighbors().contains(route.to()));
                    assertEquals(5 - hop, route.remainingTtl());
                    assertEquals(!seen.add(route.to()), route.duplicate());
                    if (!route.duplicate()) {
                        receivedThisRound.add(route.to());
                        previousHop.put(route.to(), route.from());
                        holders.add(route.to());
                    } else if (route.to().equals("phone-bridge")) {
                        if (alreadyUploaded) laterBridge = true;
                        else sharedBridge = true;
                    } else if (receivedThisRound.contains(route.to())) {
                        sharedRelay = true;
                    }
                }
                for (String sender : senders) assertEquals(2, targets.get(sender).size());
                for (var device : mesh.getDevices()) {
                    assertEquals(holders.contains(device.getDeviceId()) ? 1 : 0, device.packetCount());
                }
                assertEquals(seen.contains("phone-bridge") ? 1 : 0, arrivals.size());
                assertEquals(arrivals.size(), mesh.collectBridgeUploads().size());
                boolean more = hop < 5 && holders.stream().anyMatch(id -> !id.equals("phone-bridge"));
                assertEquals(more, mesh.canForward());
                if (!more) break;
                result = mesh.gossipOnce(arrivals::add);
            }
            assertEquals(0, mesh.gossipOnce(arrivals::add).transfers());
            clock.addAndGet(30_000);
            if (!arrivals.isEmpty()) assertTrue(mesh.deliveries().isEmpty());
            else assertEquals(holders.isEmpty() ? "DUPLICATES" : "TTL_EXPIRED",
                    mesh.deliveries().get("12345678-demo").reason());
        }
        assertTrue(sharedRelay, "Two relays selected a common receiver");
        assertTrue(sharedBridge, "The bridge received two copies in one round");
        assertTrue(laterBridge, "The bridge dropped a later round's duplicate");
        assertTrue(afterUpload, "Other branches continued after upload");
    }

    @Test
    void expiredCopiesCannotForwardAndResetClearsSeenIds() {
        for (int i = 0; i < 2; i++) {
            assertEquals(2, pay("12345678-demo", 1).transfers());
            assertFalse(mesh.canForward());
            assertEquals(0, mesh.gossipOnce(arrivals::add).transfers());
            mesh.resetMesh();
            assertTrue(mesh.recentRounds().isEmpty());
            assertTrue(mesh.snapshotMap().values().stream().allMatch(n -> n == 0));
        }
    }

    @Test
    void deadlineBlocksLateHopsWithoutAffectingNewPayments() {
        while (mesh.getDevice("phone-alice").getNeighbors().contains("phone-bridge")) mesh.resetMesh();
        pay("12345678-demo", 5);
        clock.set(29_999);
        assertEquals(1, mesh.deliveries().get("12345678-demo").remainingMs());
        pay("abcdefgh-demo", 1);
        clock.set(30_000);
        assertEquals(0, mesh.gossipOnce(arrivals::add).transfers());
        assertEquals("TIMEOUT", mesh.deliveries().get("12345678-demo").reason());
        assertEquals("PENDING", mesh.deliveries().get("abcdefgh-demo").reason());
        clock.set(60_000);
        assertEquals("TTL_EXPIRED", mesh.deliveries().get("abcdefgh-demo").reason());
        assertTrue(arrivals.isEmpty());
        mesh.resetMesh();
        assertTrue(mesh.deliveries().isEmpty());
    }

    @Test
    void deliveryAtFinalHopNeverTimesOut() {
        for (int run = 0; run < 100; run++) {
            mesh.resetMesh();
            pay("12345678-demo", 1);
            if (!arrivals.isEmpty()) {
                clock.set(60_000);
                assertTrue(mesh.deliveries().isEmpty());
                assertEquals(1, mesh.collectBridgeUploads().size());
                return;
            }
        }
        fail("Expected a direct bridge delivery");
    }

    @Test
    void secondPaymentDoesNotAdvanceFirstPayment() {
        while (mesh.getDevice("phone-alice").getNeighbors().contains("phone-bridge")) mesh.resetMesh();
        pay("12345678-demo", 5);
        assertTrue(mesh.canForward());
        var second = pay("abcdefgh-demo", 5);
        assertEquals(2, second.transfers());
        assertTrue(second.routes().stream().allMatch(t -> t.packetId().equals("abcdefgh")));
    }
}
