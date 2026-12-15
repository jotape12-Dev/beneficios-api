package dev.jotape12.beneficios.purchase;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Deriva códigos temporários sem persistir material reversível no banco. */
public final class OtpCodeGenerator {
    private static final byte[] DOMAIN = "beneficios-otp-v1".getBytes(StandardCharsets.US_ASCII);
    private final byte[] key;

    public OtpCodeGenerator(String otpKey, String jwtSecret) {
        byte[] candidate = otpKey.getBytes(StandardCharsets.UTF_8);
        if (otpKey.isBlank() || candidate.length < 32) {
            throw new IllegalStateException("COMPRA_OTP_KEY deve ser não vazia e conter pelo menos 32 bytes UTF-8");
        }
        if (MessageDigest.isEqual(candidate, jwtSecret.getBytes(StandardCharsets.UTF_8))) {
            throw new IllegalStateException("COMPRA_OTP_KEY deve ser diferente de JWT_SECRET");
        }
        this.key = candidate.clone();
    }

    public String derive(UUID pendingId, UUID walletId, Instant createdAt) {
        long epochMicros = Math.addExact(Math.multiplyExact(createdAt.getEpochSecond(), 1_000_000L),
                createdAt.getNano() / 1_000L);
        ByteBuffer message = ByteBuffer.allocate(DOMAIN.length + 16 + 16 + Long.BYTES);
        message.put(DOMAIN);
        putUuid(message, pendingId);
        putUuid(message, walletId);
        message.putLong(epochMicros);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] digest = mac.doFinal(message.array());
            int offset = digest[digest.length - 1] & 0x0f;
            int binary = ((digest[offset] & 0x7f) << 24)
                    | ((digest[offset + 1] & 0xff) << 16)
                    | ((digest[offset + 2] & 0xff) << 8)
                    | (digest[offset + 3] & 0xff);
            return String.format(java.util.Locale.ROOT, "%06d", binary % 1_000_000);
        } catch (java.security.GeneralSecurityException exception) {
            throw new IllegalStateException("HMAC-SHA256 indisponível", exception);
        }
    }

    private void putUuid(ByteBuffer target, UUID value) {
        target.putLong(value.getMostSignificantBits()).putLong(value.getLeastSignificantBits());
    }

    @Override
    public String toString() {
        return "OtpCodeGenerator[secret=REDACTED]";
    }
}
