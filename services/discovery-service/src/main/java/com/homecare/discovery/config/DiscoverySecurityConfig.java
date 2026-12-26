package com.homecare.discovery.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
public class DiscoverySecurityConfig {

    static final String DEFAULT_LOCAL_PASSWORD = "change_me_local_eureka_password";

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public UserDetailsService eurekaUserDetailsService(
            @Value("${homecare.discovery.username:eureka}") String username,
            @Value("${homecare.discovery.password:}") String password,
            PasswordEncoder passwordEncoder,
            Environment environment) {
        String normalizedUser = username != null ? username.trim() : "";
        String normalizedPass = password != null ? password.trim() : "";
        if (normalizedUser.isEmpty() || normalizedPass.isEmpty()) {
            throw new IllegalStateException("Eureka registry username and password must not be blank.");
        }
        if (environment.acceptsProfiles(Profiles.of("prod"))
                && (DEFAULT_LOCAL_PASSWORD.equals(normalizedPass) || normalizedPass.length() < 12)) {
            throw new IllegalStateException(
                    "Production EUREKA_PASSWORD must be at least 12 characters and must not use the local default.");
        }
        return new InMemoryUserDetailsManager(User.builder()
                .username(normalizedUser)
                .password(passwordEncoder.encode(normalizedPass))
                .roles("EUREKA_ADMIN")
                .build());
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            @Value("${homecare.observability.metrics-public:${homecare.lab.metrics:false}}") boolean metricsPublic)
            throws Exception {
        http
                .csrf(csrf -> csrf.ignoringRequestMatchers("/eureka/**"))
                .authorizeHttpRequests(auth -> {
                    auth.requestMatchers("/actuator/health", "/actuator/health/**").permitAll();
                    if (metricsPublic) {
                        auth.requestMatchers("/actuator/prometheus").permitAll();
                    }
                    auth.anyRequest().hasRole("EUREKA_ADMIN");
                })
                .httpBasic(Customizer.withDefaults());
        return http.build();
    }
}
