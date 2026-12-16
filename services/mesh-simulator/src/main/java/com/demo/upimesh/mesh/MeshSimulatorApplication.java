package com.demo.upimesh.mesh;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * mesh-simulator: plays the phones.
 *
 * In the real system this logic runs on Android devices talking over Bluetooth.
 * Here it is a service of its own that knows nothing about the bank's database:
 * it fetches the bank's public key over HTTP, encrypts payments, gossips them
 * between simulated phones, and uploads them through the bank's public API
 * (POST /api/bridge/ingest), exactly as a real bridge phone would.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class MeshSimulatorApplication {
    public static void main(String[] args) {
        SpringApplication.run(MeshSimulatorApplication.class, args);
    }
}
