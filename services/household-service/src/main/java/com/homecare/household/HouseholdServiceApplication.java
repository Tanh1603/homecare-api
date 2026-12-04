package com.homecare.household;

import java.time.Clock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
@ConfigurationPropertiesScan
public class HouseholdServiceApplication {

	public static void main(String[] args) {
		SpringApplication.run(HouseholdServiceApplication.class, args);
	}

	@Bean
	public Clock utcClock() {
		return Clock.systemUTC();
	}
}
