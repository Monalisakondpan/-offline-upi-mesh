package com.demo.upimesh;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import java.util.TimeZone;

/**
 * Entry point for the offline UPI mesh demo.
 *
 * Run from terminal:
 *   docker compose up -d          (starts PostgreSQL)
 *   ./mvnw spring-boot:run        (Linux/Mac)
 *   mvnw.cmd spring-boot:run      (Windows)
 *
 * Then open http://localhost:8080
 */
@SpringBootApplication
public class UpiMeshApplication {
    public static void main(String[] args) {
        // Servers run in UTC: timestamps are stored unambiguously, and the
        // JVM does not hand PostgreSQL legacy zone names such as "Asia/Calcutta"
        // (which current PostgreSQL rejects). Browsers convert to local time.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(UpiMeshApplication.class, args);
    }
}
