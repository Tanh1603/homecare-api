package com.homecare.media.config;

import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.SupabaseJwtConverterSupport;
import com.homecare.common.storage.SupabaseStorageClient;
import com.homecare.common.web.servlet.BaseApiExceptionHandler;
import com.homecare.common.web.servlet.GatewayOriginFilter;
import com.homecare.common.web.servlet.ServletApiResponseFactory;
import com.homecare.common.web.servlet.ServletCorrelationIdFilter;
import com.homecare.grpc.interceptor.WorkloadAuthServerInterceptor;
import com.homecare.media.messaging.MediaLifecycleEventConsumer;
import io.grpc.ServerInterceptor;
import net.devh.boot.grpc.server.interceptor.GrpcGlobalServerInterceptor;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Configuration
@EnableMethodSecurity
@EnableScheduling
public class MediaSecurityAndRabbitConfig {

    @Bean
    public ServletCorrelationIdFilter servletCorrelationIdFilter() {
        return new ServletCorrelationIdFilter();
    }

    @Bean
    public ServletApiResponseFactory servletApiResponseFactory() {
        return new ServletApiResponseFactory();
    }

    @Bean
    public GatewayOriginFilter gatewayOriginFilter(HomecareSecurityProperties securityProperties) {
        return new GatewayOriginFilter(
                securityProperties.getSecurity().isEnforceGateway(),
                securityProperties.getSecurity().getInternalGatewaySecret(),
                securityProperties.getInternal().getWorkloadToken());
    }

    @Bean
    @GrpcGlobalServerInterceptor
    public ServerInterceptor internalWorkloadGrpcInterceptor(HomecareSecurityProperties securityProperties) {
        return new WorkloadAuthServerInterceptor(securityProperties.getInternal().getWorkloadToken());
    }

    @Bean
    public SupabaseStorageClient supabaseStorageClient(
            @Value("${supabase.url:https://placeholder.supabase.co}") String supabaseUrl,
            @Value("${supabase.secret-key:placeholder-secret-key}") String secretKey) {
        return new SupabaseStorageClient(supabaseUrl, secretKey);
    }

    @Bean
    public TopicExchange mediaDomainExchange() {
        return new TopicExchange(DomainEventContracts.EXCHANGE, true, false);
    }

    @Bean
    public DirectExchange mediaEventsDlx() {
        return new DirectExchange(DomainEventContracts.DLX, true, false);
    }

    @Bean
    public Queue mediaLifecycleQueue() {
        return QueueBuilder.durable(MediaLifecycleEventConsumer.QUEUE)
                .withArgument("x-dead-letter-exchange", DomainEventContracts.DLX)
                .withArgument("x-dead-letter-routing-key", DomainEventContracts.dlqName(MediaLifecycleEventConsumer.QUEUE))
                .build();
    }

    @Bean
    public Queue mediaLifecycleDlq() {
        return QueueBuilder.durable(DomainEventContracts.dlqName(MediaLifecycleEventConsumer.QUEUE)).build();
    }

    @Bean
    public Binding bindMediaLifecycleDlq(Queue mediaLifecycleDlq, DirectExchange mediaEventsDlx) {
        return BindingBuilder.bind(mediaLifecycleDlq)
                .to(mediaEventsDlx)
                .with(DomainEventContracts.dlqName(MediaLifecycleEventConsumer.QUEUE));
    }

    @Bean
    public Binding bindMediaAttached(Queue mediaLifecycleQueue, TopicExchange mediaDomainExchange) {
        return BindingBuilder.bind(mediaLifecycleQueue).to(mediaDomainExchange).with(DomainEventContracts.MEDIA_ATTACHED);
    }

    @Bean
    public Binding bindMediaReservationAborted(Queue mediaLifecycleQueue, TopicExchange mediaDomainExchange) {
        return BindingBuilder.bind(mediaLifecycleQueue)
                .to(mediaDomainExchange)
                .with(DomainEventContracts.MEDIA_RESERVATION_ABORTED);
    }

    @Bean
    public Binding bindMediaDetached(Queue mediaLifecycleQueue, TopicExchange mediaDomainExchange) {
        return BindingBuilder.bind(mediaLifecycleQueue).to(mediaDomainExchange).with(DomainEventContracts.MEDIA_DETACHED);
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            ServletCorrelationIdFilter correlationIdFilter,
            GatewayOriginFilter gatewayOriginFilter) throws Exception {
        http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                "/actuator/**",
                                "/v3/api-docs/**",
                                "/swagger-ui/**",
                                "/swagger-ui.html")
                        .permitAll()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(
                                SupabaseJwtConverterSupport.createJwtAuthenticationConverter())))
                .addFilterBefore(correlationIdFilter, SecurityContextHolderFilter.class)
                .addFilterBefore(gatewayOriginFilter, SecurityContextHolderFilter.class);
        return http.build();
    }

    @RestControllerAdvice
    public static class MediaExceptionHandler extends BaseApiExceptionHandler {
        public MediaExceptionHandler(ServletApiResponseFactory responseFactory) {
            super(responseFactory);
        }
    }
}
