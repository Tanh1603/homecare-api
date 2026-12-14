package com.homecare.persistence.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

class JpaAuditingUnitTest {

    private final SecurityContextAuditorAware auditorAware = new SecurityContextAuditorAware();

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void returnsEmptyWhenUnauthenticatedOrAnonymousAndNeverFallsBackToSystem() {
        assertThat(auditorAware.getCurrentAuditor()).isEmpty();

        var anonymous = new AnonymousAuthenticationToken(
                "anon-key", "anonymousUser", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));
        SecurityContextHolder.getContext().setAuthentication(anonymous);
        assertThat(auditorAware.getCurrentAuditor()).isEmpty();

        var unauthenticated = new TestingAuthenticationToken("fake-user", "n/a");
        unauthenticated.setAuthenticated(false);
        SecurityContextHolder.getContext().setAuthentication(unauthenticated);
        assertThat(auditorAware.getCurrentAuditor()).isEmpty();
    }

    @Test
    void resolvesJwtSubjectAndDoesNotOverrideAuthenticatedHumanWithSystemScope() {
        Jwt jwt = new Jwt(
                "token", Instant.now(), Instant.now().plusSeconds(300),
                Map.of("alg", "HS256"), Map.of("sub", "admin-jwt-1"));
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));

        assertThat(auditorAware.getCurrentAuditor()).contains("admin-jwt-1");

        String insideSystemScope = SystemAuditScope.runAs("SYSTEM", () ->
                auditorAware.getCurrentAuditor().orElse(null));
        assertThat(insideSystemScope).isEqualTo("admin-jwt-1");
    }

    @Test
    void systemScopeSupportsNestingExceptionCleanupAndThreadIsolation() throws Exception {
        assertThatThrownBy(() -> SystemAuditScope.open("  "))
                .isInstanceOf(IllegalArgumentException.class);

        SystemAuditScope.runAs("system-seed", () -> {
            assertThat(auditorAware.getCurrentAuditor()).contains("system-seed");
            assertThatThrownBy(() -> SystemAuditScope.runAs("SYSTEM", () -> {
                assertThat(auditorAware.getCurrentAuditor()).contains("SYSTEM");
                throw new IllegalStateException("boom");
            })).isInstanceOf(IllegalStateException.class);
            assertThat(auditorAware.getCurrentAuditor()).contains("system-seed");
        });
        assertThat(auditorAware.getCurrentAuditor()).isEmpty();

        try (var pool = Executors.newSingleThreadExecutor()) {
            Future<String> first = pool.submit(() -> SystemAuditScope.runAs("SYSTEM",
                    () -> auditorAware.getCurrentAuditor().orElse(null)));
            assertThat(first.get()).isEqualTo("SYSTEM");
            Future<Boolean> second = pool.submit(() -> auditorAware.getCurrentAuditor().isPresent());
            assertThat(second.get()).isFalse();
        }
    }

    @Test
    void dateTimeProviderUsesInjectedClockDeterministically() {
        Instant fixed = Instant.parse("2026-12-04T10:15:30Z");
        AtomicReference<Clock> clockRef = new AtomicReference<>(Clock.fixed(fixed, ZoneOffset.UTC));
        ObjectProvider<Clock> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable(ArgumentMatchers.any()))
                .thenAnswer(inv -> clockRef.get());

        var dtp = new HomecareJpaAuditingAutoConfiguration().homecareAuditDateTimeProvider(provider);
        assertThat(dtp.getNow()).contains(fixed);

        Instant later = fixed.plusSeconds(120);
        clockRef.set(Clock.fixed(later, ZoneOffset.UTC));
        assertThat(dtp.getNow()).contains(later);
    }
}
