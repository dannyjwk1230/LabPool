package edu.labpool;

import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.JdbcUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
class SecurityConfig {
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    JdbcUserDetailsManager users(DataSource dataSource) {
        var manager = new JdbcUserDetailsManager(dataSource);
        manager.setUsersByUsernameQuery(
                "SELECT username, password_hash, true FROM app_users WHERE username = ?");
        manager.setAuthoritiesByUsernameQuery(
                "SELECT username, 'ROLE_' || role FROM app_users WHERE username = ?");
        return manager;
    }

    @Bean
    SecurityFilterChain security(HttpSecurity http, InstitutionLogin institutionLogin) {
        http.authorizeHttpRequests(auth -> auth
                        .requestMatchers("/login", "/oauth2/authorization/campus", "/login/oauth2/code/campus",
                                "/labpool.css", "/labpool.js", "/labpool-icon.png", "/error",
                                "/fonts/PretendardVariable.woff2", "/fonts/Pretendard-OFL.txt",
                                "/worker/jobs/**", "/worker/heartbeat").permitAll()
                        .requestMatchers("/admin/**").hasRole("ADMIN")
                        .requestMatchers("/instructor/**").hasRole("INSTRUCTOR")
                        .requestMatchers("/student/**").hasRole("STUDENT")
                        .anyRequest().authenticated())
                .csrf(csrf -> csrf.ignoringRequestMatchers("/worker/jobs/**", "/worker/heartbeat"))
                .formLogin(login -> login.loginPage("/login").defaultSuccessUrl("/", true));
        if (institutionLogin.enabled()) {
            http.oauth2Login(login -> login.loginPage("/login")
                    .userInfoEndpoint(user -> user.oidcUserService(institutionLogin::authenticate))
                    .defaultSuccessUrl("/", true).failureUrl("/login?ssoError"));
        }
        return http.build();
    }
}
