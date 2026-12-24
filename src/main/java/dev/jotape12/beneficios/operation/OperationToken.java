package dev.jotape12.beneficios.operation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Token de serviço da rota de agregados. Vazio = rota desligada. */
@Component
public class OperationToken {
    public static final String HEADER = "X-Operacao-Token";
    static final int MIN_BYTES = 32;

    private final byte[] expectedHash;

    public OperationToken(@Value("${app.operacao.token:}") String token) {
        if (token.isBlank()) {
            expectedHash = null;
            return;
        }
        if (token.getBytes(StandardCharsets.UTF_8).length < MIN_BYTES) {
            throw new IllegalArgumentException("app.operacao.token deve ter ao menos " + MIN_BYTES + " bytes");
        }
        expectedHash = sha256(token);
    }

    public boolean isConfigured() { return expectedHash != null; }

    /** Compara hashes de mesmo tamanho em tempo constante; nem o comprimento do token vaza. */
    public boolean matches(String candidate) {
        return expectedHash != null && candidate != null && MessageDigest.isEqual(expectedHash, sha256(candidate));
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
