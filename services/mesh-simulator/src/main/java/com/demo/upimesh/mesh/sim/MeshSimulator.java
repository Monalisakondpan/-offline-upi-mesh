package com.demo.upimesh.mesh.sim;

import com.demo.upimesh.mesh.phone.MeshPacket;
import com.demo.upimesh.mesh.phone.PhoneCrypto;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The pretend Bluetooth mesh: four offline phones in a basement and one phone
 * outside with 4G (the bridge).
 *
 * Gossip: every phone copies every packet it holds to every other phone; each
 * hop uses up one TTL. (Real BLE gossip is pairwise as phones come into range;
 * one all-to-all round is the same thing fast-forwarded.)
 *
 * State is in memory and this service runs as ONE replica: the mesh is a
 * single shared world in the demo. Everything that matters (money) lives in
 * payment-service, which is the part that scales.
 */
@Service
public class MeshSimulator {

    private static final Logger log = LoggerFactory.getLogger(MeshSimulator.class);
    public static final String SENDER_DEVICE = "phone-sender";

    private final Map<String, VirtualDevice> devices = new LinkedHashMap<>();
    /** Hashes of packets the bank has confirmed it has (any outcome but ERROR). */
    private final Set<String> knownToBank = ConcurrentHashMap.newKeySet();

    public MeshSimulator(MeterRegistry registry) {
        for (String id : List.of("phone-sender", "phone-stranger1", "phone-stranger2", "phone-stranger3")) {
            devices.put(id, new VirtualDevice(id, false));
        }
        devices.put("phone-bridge", new VirtualDevice("phone-bridge", true));
        Gauge.builder("upi.mesh.packets.held", this, MeshSimulator::packetCopies)
                .description("Packet copies currently carried by simulated phones")
                .register(registry);
    }

    public Collection<VirtualDevice> devices() {
        return devices.values();
    }

    public synchronized void inject(MeshPacket packet) {
        devices.get(SENDER_DEVICE).hold(packet);
        log.info("Packet {} injected at {} (TTL={})", packet.packetId().substring(0, 8), SENDER_DEVICE, packet.ttl());
    }

    /** One gossip round. Returns how many packet copies moved. */
    public synchronized int gossipOnce() {
        Map<VirtualDevice, List<MeshPacket>> snapshot = new LinkedHashMap<>();
        devices.values().forEach(d -> snapshot.put(d, new ArrayList<>(d.packets())));
        int transfers = 0;
        for (var entry : snapshot.entrySet()) {
            for (MeshPacket packet : entry.getValue()) {
                if (packet.ttl() <= 0) continue;
                for (VirtualDevice other : devices.values()) {
                    if (other != entry.getKey() && !other.holds(packet.packetId())) {
                        other.hold(packet.hopped());
                        transfers++;
                    }
                }
            }
        }
        log.info("Gossip round: {} transfers", transfers);
        return transfers;
    }

    public synchronized Map<String, Integer> counts() {
        Map<String, Integer> m = new LinkedHashMap<>();
        devices.values().forEach(d -> m.put(d.deviceId(), d.packetCount()));
        return m;
    }

    /** Everything held by phones that have internet: what gets uploaded. */
    public synchronized List<BridgeUpload> pendingUploads() {
        List<BridgeUpload> out = new ArrayList<>();
        for (VirtualDevice d : devices.values()) {
            if (d.hasInternet()) {
                d.packets().forEach(p -> out.add(new BridgeUpload(d.deviceId(), p)));
            }
        }
        return out;
    }

    public void markKnownToBank(MeshPacket packet) {
        knownToBank.add(PhoneCrypto.sha256Hex(packet.ciphertext()));
    }

    /**
     * Distinct payments that exist only on phones. Phones keep their copies after
     * a bridge uploads, so "held by a phone" does not mean "unknown to the bank".
     */
    public synchronized long notYetAtBank() {
        return devices.values().stream()
                .flatMap(d -> d.packets().stream())
                .map(p -> PhoneCrypto.sha256Hex(p.ciphertext()))
                .distinct()
                .filter(h -> !knownToBank.contains(h))
                .count();
    }

    public synchronized void reset() {
        devices.values().forEach(VirtualDevice::clear);
        knownToBank.clear();
    }

    private synchronized int packetCopies() {
        return devices.values().stream().mapToInt(VirtualDevice::packetCount).sum();
    }

    public record BridgeUpload(String bridgeNodeId, MeshPacket packet) {}
}
