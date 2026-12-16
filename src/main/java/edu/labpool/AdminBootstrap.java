package edu.labpool;

import java.nio.charset.StandardCharsets;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
class AdminBootstrap implements ApplicationRunner {
    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final Environment environment;

    AdminBootstrap(JdbcClient jdbc, PasswordEncoder passwords, Environment environment) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.environment = environment;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments arguments) {
        String password = environment.getProperty("LABPOOL_ADMIN_PASSWORD", "");
        if (password.isEmpty()) return;
        jdbc.sql("SELECT 1 FROM pg_advisory_xact_lock(hashtext(current_schema() || '.labpool-admin')::bigint)")
                .query(Integer.class).single();
        if (jdbc.sql("SELECT EXISTS (SELECT FROM app_users WHERE role = 'ADMIN')").query(Boolean.class).single()) return;
        String username = environment.getProperty("LABPOOL_ADMIN_USERNAME", "admin");
        if (!username.matches("[A-Za-z0-9][A-Za-z0-9._-]{2,47}") || password.length() < 12
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalArgumentException("Configure a valid bootstrap username and a password of 12 characters or more, up to 72 UTF-8 bytes");
        }
        int created = jdbc.sql("""
                INSERT INTO app_users (username, display_name, role, password_hash)
                VALUES (?, ?, 'ADMIN', ?) ON CONFLICT DO NOTHING
                """).params(username, "최고관리자", passwords.encode(password)).update();
        if (created != 1) throw new IllegalStateException("The bootstrap administrator username is already in use");
    }
}
