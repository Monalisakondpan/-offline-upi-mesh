package com.demo.upimesh.mesh;

import com.demo.upimesh.mesh.phone.PaymentInstruction;
import com.demo.upimesh.mesh.phone.PhoneCrypto;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.MGF1ParameterSpec;
import java.util.Base64;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Contract test: a packet made by this service must be readable by payment-service.
 * Decrypts with the exact steps of payment-service's HybridCryptoService.decrypt
 * and checks the JSON field names it expects.
 */
class PhoneCryptoTest {

    private final ObjectMapper json = new ObjectMapper();
    private final PhoneCrypto crypto = new PhoneCrypto(json);

    @Test
    void bankCanDecryptWhatThePhoneEncrypted() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        KeyPair bank = g.generateKeyPair();
        PaymentInstruction sent = new PaymentInstruction("alice@demo", "bob@demo", new BigDecimal("12.50"),
                PhoneCrypto.sha256Hex("1234"), "nonce-1", 1_700_000_000_000L);

        String packet = crypto.encrypt(sent, PhoneCrypto.parsePublicKey(
                Base64.getEncoder().encodeToString(bank.getPublic().getEncoded())));

        ByteBuffer buf = ByteBuffer.wrap(Base64.getDecoder().decode(packet));
        byte[] wrapped = new byte[256], iv = new byte[12], sealed = new byte[buf.remaining() - 268];
        buf.get(wrapped).get(iv).get(sealed);
        Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
        rsa.init(Cipher.DECRYPT_MODE, bank.getPrivate(),
                new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
        Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(rsa.doFinal(wrapped), "AES"), new GCMParameterSpec(128, iv));
        JsonNode got = json.readTree(aes.doFinal(sealed));

        assertEquals(Set.of("senderVpa", "receiverVpa", "amount", "pinHash", "nonce", "signedAt"),
                Set.copyOf(iterable(got.fieldNames())));
        assertEquals("alice@demo", got.get("senderVpa").asText());
        assertEquals(0, new BigDecimal("12.50").compareTo(got.get("amount").decimalValue()));
        // SHA-256("1234"): the value payment-service's BCrypt PIN hash was made from
        assertEquals("03ac674216f3e15c761ee1a5e255f067953623c8b388b4459e13f978d7c846f4", got.get("pinHash").asText());
    }

    @Test
    void samePaymentTwiceGivesDifferentPackets() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        var key = g.generateKeyPair().getPublic();
        PaymentInstruction p = new PaymentInstruction("a@demo", "b@demo", BigDecimal.ONE, "h", "n", 1L);
        assertNotEquals(crypto.encrypt(p, key), crypto.encrypt(p, key), "fresh AES key and IV every time");
    }

    @Test
    void garbageKeyIsRefused() {
        assertThrows(IllegalStateException.class, () -> PhoneCrypto.parsePublicKey("not-a-key"));
    }

    private static <T> java.util.List<T> iterable(java.util.Iterator<T> it) {
        java.util.List<T> out = new java.util.ArrayList<>();
        it.forEachRemaining(out::add);
        return out;
    }
}
