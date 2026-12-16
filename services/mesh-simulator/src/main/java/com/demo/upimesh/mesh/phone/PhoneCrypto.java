package com.demo.upimesh.mesh.phone;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;

/**
 * What the sender's phone does before going offline: hybrid encryption with
 * the bank's public key (the same scheme as TLS / PGP).
 *
 *   payload  AES-256-GCM with a fresh one-time key (fast, tamper-evident)
 *   AES key  RSA-OAEP-SHA256 with the bank's public key
 *   packet   base64( [256 B encrypted AES key][12 B IV][ciphertext + 16 B tag] )
 *
 * Only the bank holds the private key, so relay phones carry packets they cannot read.
 */
@Component
public class PhoneCrypto {

    private final SecureRandom random = new SecureRandom();
    private final ObjectMapper json;

    public PhoneCrypto(ObjectMapper json) {
        this.json = json;
    }

    public String encrypt(PaymentInstruction instruction, PublicKey bankKey) {
        try {
            byte[] plaintext = json.writeValueAsBytes(instruction);

            KeyGenerator kg = KeyGenerator.getInstance("AES");
            kg.init(256);
            SecretKey aesKey = kg.generateKey();
            byte[] iv = new byte[12];
            random.nextBytes(iv);
            Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
            aes.init(Cipher.ENCRYPT_MODE, aesKey, new GCMParameterSpec(128, iv));
            byte[] sealed = aes.doFinal(plaintext);

            Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
            rsa.init(Cipher.ENCRYPT_MODE, bankKey, new OAEPParameterSpec(
                    "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
            byte[] wrappedKey = rsa.doFinal(aesKey.getEncoded());

            return Base64.getEncoder().encodeToString(ByteBuffer
                    .allocate(wrappedKey.length + iv.length + sealed.length)
                    .put(wrappedKey).put(iv).put(sealed).array());
        } catch (GeneralSecurityException | java.io.IOException e) {
            throw new IllegalStateException("Could not encrypt the payment", e);
        }
    }

    /** The bank publishes its key as base64 X.509 (SubjectPublicKeyInfo). */
    public static PublicKey parsePublicKey(String base64) {
        try {
            return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(base64)));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("payment-service sent an unusable public key", e);
        }
    }

    public static String sha256Hex(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
