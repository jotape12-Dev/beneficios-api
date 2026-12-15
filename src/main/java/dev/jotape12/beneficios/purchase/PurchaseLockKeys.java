package dev.jotape12.beneficios.purchase;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;

final class PurchaseLockKeys {
    private PurchaseLockKeys() { }

    static long advisory(UUID establishmentId, String key) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((establishmentId + "|" + key).getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 indisponível", exception);
        }
    }
}
