package com.mealplanner.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Boot 4 no longer exposes a plain {@link ObjectMapper} bean by default; it configures Jackson
 * internally. Several components here need one for the tool JSON payloads, so it is declared
 * explicitly.
 */
@Configuration
public class JacksonConfig {

	@Bean
	public ObjectMapper objectMapper() {
		return new ObjectMapper();
	}
}
