package edu.labpool;

import java.net.URI;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class InstitutionLogin {
    record Account(String username, String role) {}

    private final JdbcClient jdbc;
    private final ServerRegistry servers;
    private final boolean enabled;
    private final String issuer;
    private final OidcUserService delegate = new OidcUserService();

    InstitutionLogin(JdbcClient jdbc, ServerRegistry servers, @Value("${labpool.oidc.enabled}") boolean enabled,
                     @Value("${labpool.oidc.issuer}") String issuer) {
        this.jdbc = jdbc;
        this.servers = servers;
        this.enabled = enabled;
        this.issuer = issuer;
    }

    boolean enabled() { return enabled; }

    OidcUser authenticate(OidcUserRequest request) {
        var external = delegate.loadUser(request);
        var account = linkedAccount(external.getIdToken().getClaimAsString("iss"), external.getSubject());
        return new DefaultOidcUser(List.of(new SimpleGrantedAuthority("ROLE_" + account.role())),
                external.getIdToken(), external.getUserInfo()) {
            @Override
            public String getName() {
                return account.username();
            }
        };
    }

    Account linkedAccount(String verifiedIssuer, String subject) {
        if (!enabled || !issuer.equals(verifiedIssuer) || subject == null || subject.isBlank()) {
            throw new OAuth2AuthenticationException("institution_identity");
        }
        return jdbc.sql("SELECT username, role FROM app_users WHERE oidc_issuer = ? AND oidc_subject = ? AND role <> 'ADMIN'")
                .params(verifiedIssuer, subject).query((row, index) -> new Account(row.getString(1), row.getString(2)))
                .optional().orElseThrow(() -> new OAuth2AuthenticationException("institution_unlinked"));
    }

    @Transactional
    void link(String actor, String username, String subject) {
        boolean admin = jdbc.sql("SELECT EXISTS (SELECT FROM app_users WHERE username = ? AND role = 'ADMIN')")
                .param(actor).query(Boolean.class).single();
        if (!admin || !enabled) throw new LabService.Rejected("기관 로그인 설정과 관리자 권한을 확인하세요.");
        subject = subject.strip();
        if (subject.isBlank() || subject.length() > 255 || subject.chars().anyMatch(Character::isISOControl)) {
            throw new LabService.Rejected("기관에서 확인한 OIDC 식별자(sub)를 입력하세요.");
        }
        try {
            int changed = jdbc.sql("""
                    UPDATE app_users SET oidc_issuer = ?, oidc_subject = ?
                    WHERE username = ? AND role IN ('INSTRUCTOR','STUDENT') AND oidc_subject IS NULL
                    """).params(issuer, subject, username.strip()).update();
            if (changed != 1) throw new LabService.Rejected("등록된 학생·담당자 중 아직 연동하지 않은 계정을 선택하세요.");
        } catch (DuplicateKeyException duplicate) {
            throw new LabService.Rejected("이미 다른 계정과 연결된 기관 식별자입니다.");
        }
        servers.audit(actor, "ACCOUNT_SSO_LINK", username.strip());
    }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "labpool.oidc.enabled", havingValue = "true")
class OidcClientConfiguration {
    @Bean
    ClientRegistrationRepository institutionClient(@Value("${labpool.oidc.issuer}") String issuer,
                                                    @Value("${labpool.oidc.client-id}") String id,
                                                    @Value("${labpool.oidc.client-secret}") String secret) {
        URI location = URI.create(issuer);
        if (!"https".equals(location.getScheme()) || location.getHost() == null || location.getUserInfo() != null
                || location.getQuery() != null || location.getFragment() != null || id.isBlank() || secret.isBlank()) {
            throw new IllegalArgumentException("Configure an HTTPS OIDC issuer, client ID and client secret");
        }
        return new InMemoryClientRegistrationRepository(ClientRegistrations.fromIssuerLocation(issuer)
                .registrationId("campus").clientId(id).clientSecret(secret).clientName("기관 계정")
                .scope("openid").build());
    }
}
