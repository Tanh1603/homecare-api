package com.homecare.persistence.audit;

import java.util.Optional;
import org.springframework.data.domain.AuditorAware;
import org.springframework.security.authentication.AuthenticationTrustResolver;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Resolves the trusted auditor identity from Spring Security first (excluding anonymous/unauthenticated),
 * falling back only to an explicit {@link SystemAuditScope}, and returning {@link Optional#empty()} when unresolved.
 */
public class SecurityContextAuditorAware implements AuditorAware<String> {

    private static final String ANONYMOUS_USER = "anonymousUser";
    private final AuthenticationTrustResolver trustResolver = new AuthenticationTrustResolverImpl();

    @Override
    public Optional<String> getCurrentAuditor() {
        Optional<String> authenticated = resolveAuthenticatedActor();
        if (authenticated.isPresent()) {
            return authenticated;
        }
        return SystemAuditScope.currentActor();
    }

    private Optional<String> resolveAuthenticatedActor() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || trustResolver.isAnonymous(auth)) {
            return Optional.empty();
        }
        Object principal = auth.getPrincipal();
        if (principal instanceof Jwt jwt) {
            return trimToEmptyOptional(jwt.getSubject());
        }
        String name = auth.getName();
        if (ANONYMOUS_USER.equalsIgnoreCase(name)) {
            return Optional.empty();
        }
        return trimToEmptyOptional(name);
    }

    private static Optional<String> trimToEmptyOptional(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? Optional.empty() : Optional.of(trimmed);
    }
}
