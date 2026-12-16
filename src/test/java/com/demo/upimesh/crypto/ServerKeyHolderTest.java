package com.demo.upimesh.crypto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ServerKeyHolderTest {

    @Test
    void generatesKeysOnFirstStartAndReusesThemAfterRestart(@TempDir Path dir) throws Exception {
        ServerKeyHolder firstStart = new ServerKeyHolder(dir);
        firstStart.init();
        assertTrue(Files.exists(dir.resolve(ServerKeyHolder.PRIVATE_KEY_FILE)));
        assertTrue(Files.exists(dir.resolve(ServerKeyHolder.PUBLIC_KEY_FILE)));

        ServerKeyHolder afterRestart = new ServerKeyHolder(dir);
        afterRestart.init();

        assertEquals(firstStart.getPublicKeyBase64(), afterRestart.getPublicKeyBase64());
        assertArrayEquals(firstStart.getPrivateKey().getEncoded(), afterRestart.getPrivateKey().getEncoded());
        assertEquals(firstStart.fingerprint(), afterRestart.fingerprint());
    }

    @Test
    void differentKeyDirectoriesGiveDifferentKeys(@TempDir Path a, @TempDir Path b) throws Exception {
        ServerKeyHolder one = new ServerKeyHolder(a);
        one.init();
        ServerKeyHolder two = new ServerKeyHolder(b);
        two.init();
        assertNotEquals(one.fingerprint(), two.fingerprint());
    }
}
