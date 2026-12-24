package dev.jotape12.beneficios.operation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import org.junit.jupiter.api.Test;

class OperationTokenTest {
    private static final String TOKEN = "token-ficticio-de-servico-com-32-bytes";

    @Test
    void blankTokenKeepsTheRouteDisabled() {
        assertThat(new OperationToken("").isConfigured()).isFalse();
        assertThat(new OperationToken("   ").isConfigured()).isFalse();
        assertThat(new OperationToken("").matches("")).isFalse();
        assertThat(new OperationToken("").matches(null)).isFalse();
    }

    @Test
    void shortTokenPreventsStartup() {
        assertThatIllegalArgumentException().isThrownBy(() -> new OperationToken("x".repeat(31)));
        assertThat(new OperationToken("x".repeat(32)).isConfigured()).isTrue();
    }

    @Test
    void onlyTheExactTokenMatches() {
        OperationToken token = new OperationToken(TOKEN);
        assertThat(token.matches(TOKEN)).isTrue();
        for (String wrong : new String[] {null, "", TOKEN + "x", TOKEN.substring(1), TOKEN.toUpperCase()}) {
            assertThat(token.matches(wrong)).isFalse();
        }
    }
}
