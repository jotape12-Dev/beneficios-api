package dev.jotape12.beneficios.wallet;

import java.sql.SQLException;
import org.springframework.jdbc.core.JdbcTemplate;

public final class PostgresLockTimeouts {
    private PostgresLockTimeouts() { }

    public static void configureLocalTimeout(JdbcTemplate jdbc, String timeout) {
        jdbc.query("SELECT set_config('lock_timeout', ?, true)", result -> { result.next(); return null; }, timeout);
    }

    public static boolean causedByLockTimeout(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException && "55P03".equals(sqlException.getSQLState())) return true;
        }
        return false;
    }
}
