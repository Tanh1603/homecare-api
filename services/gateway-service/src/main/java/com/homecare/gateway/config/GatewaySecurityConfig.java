package com.homecare.gateway.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.security.web.server.SecurityWebFilterChain;

@Configuration
@EnableWebFluxSecurity
public class GatewaySecurityConfig {
    @Value("${homecare.observability.metrics-public:${homecare.lab.metrics:false}}")
    private boolean metricsPublic;

    @Bean
    public SecurityWebFilterChain springSecurityFilterChain(
            ServerHttpSecurity http,
            GatewayErrorHandlers errorHandlers) {
        http
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .authorizeExchange(exchanges -> exchanges
                        .pathMatchers("/internal/**").denyAll()
                        .pathMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                        .pathMatchers(HttpMethod.GET, metricsPublic
                                ? new String[]{"/actuator/health/readiness", "/actuator/health/liveness", "/actuator/prometheus"}
                                : new String[]{"/actuator/health"}).permitAll()
                        .pathMatchers(HttpMethod.OPTIONS, "/api/v1/ai/conversations/*/runs/*/stream").permitAll()
                        .pathMatchers("/api/v1/payments/vnpay/ipn").permitAll()
                        .pathMatchers(
                                HttpMethod.GET,
                                "/api/v1/providers/current",
                                "/api/v1/providers/current/**",
                                "/api/v1/providers/*/manage-profile",
                                "/api/v1/providers/*/credentials",
                                "/api/v1/providers/*/technician-credentials",
                                "/api/v1/providers/*/eligibility",
                                "/api/v1/technicians/me",
                                "/api/v1/technicians/me/**",
                                "/api/v1/technicians/*/schedules",
                                "/api/v1/technicians/*/calendar",
                                "/api/v1/technicians/*/schedule-audits",
                                "/api/v1/technicians/*/weekly-schedules",
                                "/api/v1/technicians/*/weekly-schedules/**",
                                "/api/v1/technicians/*/schedule-exceptions",
                                "/api/v1/technicians/*/schedule-exceptions/**",
                                "/api/v1/technicians/*/credentials",
                                "/api/v1/technicians/*/credentials/**",
                                "/api/v1/technicians/*/eligibility")
                        .authenticated()
                        .pathMatchers(
                                HttpMethod.GET,
                                "/api/v1/service-categories",
                                "/api/v1/service-categories/*",
                                "/api/v1/services",
                                "/api/v1/services/*",
                                "/api/v1/services/*/availability",
                                "/api/v1/providers",
                                "/api/v1/providers/*",
                                "/api/v1/providers/*/service-reviews",
                                "/api/v1/providers/*/service-reviews/summary",
                                "/api/v1/technicians",
                                "/api/v1/technicians/*",
                                "/api/v1/products",
                                "/api/v1/products/*",
                                "/api/v1/products/compatible",
                                "/api/v1/products/*/reviews",
                                "/api/v1/products/*/reviews/summary")
                        .permitAll()
                        .pathMatchers(
                                "/swagger-ui.html",
                                "/swagger-ui/**",
                                "/v3/api-docs/**",
                                "/webjars/**",
                                "/*-service/v3/api-docs/**",
                                "/household-service/v3/api-docs/**",
                                "/provider-service/v3/api-docs/**",
                                "/booking-service/v3/api-docs/**",
                                "/commerce-service/v3/api-docs/**",
                                "/review-service/v3/api-docs/**",
                                "/notification-service/v3/api-docs/**")
                        .permitAll()
                        .anyExchange().authenticated())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(errorHandlers)
                        .accessDeniedHandler(errorHandlers))
                .oauth2ResourceServer(oauth2 -> oauth2
                        .authenticationEntryPoint(errorHandlers)
                        .accessDeniedHandler(errorHandlers)
                        .jwt(jwt -> {
                        }));

        return http.build();
    }

    @Bean
    public ReactiveJwtDecoder reactiveJwtDecoder(
            @Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri}") String jwkSetUri,
            GatewayAuthProperties authProperties) {
        NimbusReactiveJwtDecoder decoder = NimbusReactiveJwtDecoder.withJwkSetUri(jwkSetUri)
                .jwsAlgorithms(algorithms -> {
                    algorithms.add(SignatureAlgorithm.ES256);
                    algorithms.add(SignatureAlgorithm.RS256);
                })
                .build();

        List<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>();
        validators.add(new JwtTimestampValidator());
        String issuer = authProperties != null ? authProperties.getJwtIssuer() : null;
        if (issuer != null && !issuer.isBlank()) {
            validators.add(new JwtIssuerValidator(issuer.trim()));
        } else {
            validators.add(token -> OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "JWT issuer is not configured", null)));
        }
        String audience = authProperties != null ? authProperties.getJwtAudience() : null;
        if (audience != null && !audience.isBlank()) {
            String expectedAudience = audience.trim();
            validators.add(new JwtClaimValidator<Object>("aud", aud -> {
                if (aud instanceof String value) {
                    return expectedAudience.equals(value);
                }
                if (aud instanceof Collection<?> values) {
                    return values.contains(expectedAudience);
                }
                return false;
            }));
        } else {
            validators.add(token -> OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "JWT audience is not configured", null)));
        }
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(validators));
        return decoder;
    }
}
