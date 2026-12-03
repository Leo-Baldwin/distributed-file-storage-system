package com.leo.dfss.crypto;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class InviteFileTest {

    @TempDir
    Path dir;

    private static final KeyFile.Argon2Settings FAST = new KeyFile.Argon2Settings(8 * 1024, 1, 1);
    private final ClusterToken token = ClusterToken.generate();

    private Path write(long expires) throws IOException {
        Path f = dir.resolve("invite-" + System.nanoTime() + ".dfs");
        InviteFile.create(f, new InviteFile.Invite(token, List.of("a:9000", "b:9000"), expires), "correct horse".toCharArray(), FAST);
        return f;
    }

    @Test
    void anInvite_opensWithItsPassphrase_andCarriesTokenAndCoordinators() throws Exception {
        Path f = write(System.currentTimeMillis() + 60_000);
        InviteFile.Invite i = InviteFile.open(f, "correct horse".toCharArray());
        assertArrayEquals(token.secret(), i.token().secret());
        assertEquals(List.of("a:9000", "b:9000"), i.coordinators());
        String text = Files.readString(f);
        assertFalse(text.contains("a:9000") || text.contains(java.util.HexFormat.of().formatHex(token.secret())),
                "nothing readable without the passphrase");
    }

    @Test
    void wrongPassphrase_tamperingAndExpiry_areRefused() throws Exception {
        Path f = write(System.currentTimeMillis() + 60_000);
        assertThrows(KeyFile.WrongPassphraseException.class, () -> InviteFile.open(f, "wrong".toCharArray()));

        String text = Files.readString(f);
        int at = text.indexOf("\"sealed\":\"") + 12;
        char c = text.charAt(at);
        Files.writeString(f, text.substring(0, at) + (c == 'A' ? 'B' : 'A') + text.substring(at + 1));
        assertThrows(KeyFile.WrongPassphraseException.class, () -> InviteFile.open(f, "correct horse".toCharArray()));

        Path old = write(System.currentTimeMillis() - 1);
        IOException e = assertThrows(IOException.class, () -> InviteFile.open(old, "correct horse".toCharArray()));
        assertTrue(e.getMessage().contains("expired"), e.getMessage());
    }

    @Test
    void anInviteIsNeverOverwritten() throws Exception {
        Path f = write(System.currentTimeMillis() + 60_000);
        assertThrows(IOException.class, () -> InviteFile.create(f,
                new InviteFile.Invite(token, List.of("x:1"), Long.MAX_VALUE), "long enough phrase".toCharArray(), FAST));
    }

    @Test
    void aShortPassphrase_isRefused() {
        assertThrows(IllegalArgumentException.class, () -> InviteFile.create(dir.resolve("short.dfs"),
                new InviteFile.Invite(token, List.of("x:1"), Long.MAX_VALUE), "short".toCharArray(), FAST));
    }
}
