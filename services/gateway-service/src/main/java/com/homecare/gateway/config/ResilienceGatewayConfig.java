package com.homecare.gateway.config;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.cloud.gateway.filter.FilterDefinition;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Attaches Resilience4j CircuitBreaker filters and timeouts to non-payment, non-SSE
 * microservice routes when the `resilience` Spring profile is active.
 * Excludes `commerce-service-route` (payment/checkout semantics) and `ai-service-route` (SSE streaming).
 */
@Configuration
@Profile("resilience")
public class ResilienceGatewayConfig implements BeanPostProcessor {

    private static final Set<String> EXCLUDED_ROUTES = Set.of(
            "commerce-service-route",
            "ai-service-route");

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        if (bean instanceof GatewayProperties props) {
            for (RouteDefinition route : props.getRoutes()) {
                String id = route.getId();
                if (id == null || !id.endsWith("-service-route") || EXCLUDED_ROUTES.contains(id)) {
                    continue;
                }
                boolean alreadyAttached = route.getFilters().stream()
                        .anyMatch(f -> "CircuitBreaker".equalsIgnoreCase(f.getName()));
                if (!alreadyAttached) {
                    FilterDefinition cb = new FilterDefinition();
                    cb.setName("CircuitBreaker");
                    Map<String, String> args = new LinkedHashMap<>();
                    args.put("name", id);
                    args.put("statusCodes[0]", "500");
                    args.put("statusCodes[1]", "502");
                    args.put("statusCodes[2]", "503");
                    args.put("statusCodes[3]", "504");
                    cb.setArgs(args);
                    route.getFilters().add(cb);
                }
            }
        }
        return bean;
    }
}
