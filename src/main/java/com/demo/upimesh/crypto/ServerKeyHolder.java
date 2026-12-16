package com.demo.upimesh.crypto;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * Holds the server's RSA keypair.
 *
 * On first start a 2048-bit keypair is generated and written as PEM files to
 * {@code upi.mesh.key-dir} (default {@code ./keys}, git-ignored). Later starts
 * load the same keys, so packets that were encrypted before a restart, and are
 * still travelling through the mesh, can still be decrypted.
 *
 * Production would keep the private key in an HSM or a KMS (AWS KMS, HashiCorp
 * Vault) and never on disk; the rest of the code would not change.
 */
@Component
public class ServerKeyHolder {

    private static final Logger log = LoggerFactory.getLogger(ServerKeyHolder.class);

    static final String PRIVATE_KEY_FILE = "server-private.pem";
    static final String PUBLIC_KEY_FILE = "server-public.pem";

    private final Path keyDir;
    private KeyPair keyPair;

    public ServerKeyHolder(@Value("${upi.mesh.key-dir:./keys}") Path keyDir) {
        this.keyDir = keyDir;
    }

    @PostConstruct
    public void init() throws IOException, GeneralSecurityException {
        Path privateFile = keyDir.resolve(PRIVATE_KEY_FILE);
        Path publicFile = keyDir.resolve(PUBLIC_KEY_FILE);

        // Kubernetes: the keys come from a Secret mounted read-only, so just load them.
        if (Files.exists(privateFile) && Files.exists(publicFile)) {
            keyPair = load(privateFile, publicFile);
            log.info("Loaded server RSA keypair from {} (fingerprint {})", keyDir.toAbsolutePath(), fingerprint());
            return;
        }
        // Docker Compose: several replicas share one volume and may all start at
        // once. A file lock makes exactly one of them generate the keypair; the
        // others wait, then load it. Every replica must hold the SAME key, or a
        // packet encrypted for one could not be decrypted by another.
        Files.createDirectories(keyDir);
        try (FileChannel channel = FileChannel.open(keyDir.resolve(".lock"),
                     StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            if (Files.exists(privateFile) && Files.exists(publicFile)) {
                keyPair = load(privateFile, publicFile);
                log.info("Loaded server RSA keypair from {} (fingerprint {})", keyDir.toAbsolutePath(), fingerprint());
            } else {
                KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
                gen.initialize(2048);
                keyPair = gen.generateKeyPair();
                save(privateFile, publicFile);
                log.info("Generated new server RSA keypair in {} (fingerprint {})", keyDir.toAbsolutePath(), fingerprint());
            }
        }
    }

    public PublicKey getPublicKey() {
        return keyPair.getPublic();
    }

    public PrivateKey getPrivateKey() {
        return keyPair.getPrivate();
    }

    public String getPublicKeyBase64() {
        return Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded());
    }

    /** First 16 hex chars of SHA-256(public key): a short id to tell keys apart. */
    public String fingerprint() {
        return HybridCryptoService.sha256Hex(keyPair.getPublic().getEncoded()).substring(0, 16);
    }

    // ------------------------------------------------------------ PEM files

    private KeyPair load(Path privateFile, Path publicFile) throws IOException, GeneralSecurityException {
        KeyFactory rsa = KeyFactory.getInstance("RSA");
        PrivateKey privateKey = rsa.generatePrivate(new PKCS8EncodedKeySpec(readPem(privateFile)));
        PublicKey publicKey = rsa.generatePublic(new X509EncodedKeySpec(readPem(publicFile)));
        return new KeyPair(publicKey, privateKey);
    }

    private void save(Path privateFile, Path publicFile) throws IOException {
        writePem(privateFile, "PRIVATE KEY", keyPair.getPrivate().getEncoded());
        writePem(publicFile, "PUBLIC KEY", keyPair.getPublic().getEncoded());
        try {
            Files.setPosixFilePermissions(privateFile, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException windows) {
            // Windows has no POSIX permissions; the folder is git-ignored instead.
        }
    }

    private static void writePem(Path file, String type, byte[] der) throws IOException {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        Files.writeString(file, "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n");
    }

    private static byte[] readPem(Path file) throws IOException {
        String base64 = Files.readString(file)
                .replaceAll("-----(BEGIN|END) [A-Z ]+-----", "")
                .replaceAll("\\s", "");
        return Base64.getDecoder().decode(base64);
    }
}
