package com.homecare.persistence.audit;

import jakarta.persistence.EntityManagerFactory;
import java.time.Clock;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;

@AutoConfiguration(after = {
        HibernateJpaAutoConfiguration.class,
        DataJpaRepositoriesAutoConfiguration.class
})
@ConditionalOnClass({ EnableJpaAuditing.class, JpaRepository.class, EntityManagerFactory.class })
@ConditionalOnBean(EntityManagerFactory.class)
@EnableJpaAuditing(
        auditorAwareRef = "homecareAuditorAware",
        dateTimeProviderRef = "homecareAuditDateTimeProvider")
public class HomecareJpaAuditingAutoConfiguration {

    @Bean(name = "homecareAuditorAware")
    @ConditionalOnMissingBean(name = "homecareAuditorAware")
    public AuditorAware<String> homecareAuditorAware() {
        return new SecurityContextAuditorAware();
    }

    @Bean(name = "homecareAuditDateTimeProvider")
    @ConditionalOnMissingBean(name = "homecareAuditDateTimeProvider")
    public DateTimeProvider homecareAuditDateTimeProvider(ObjectProvider<Clock> clockProvider) {
        return () -> Optional.of(clockProvider.getIfAvailable(Clock::systemUTC).instant());
    }
}
