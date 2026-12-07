package com.duolinfo.ia.proj.config;

import java.util.Arrays;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
public class CorsConfig {

	@Value("${CORS_ALLOWED_ORIGINS:*}")
	private String allowedOrigins;

	@Value("${app.cors.allow-all-origins:${APP_CORS_ALLOW_ALL_ORIGINS:true}}")
	private boolean allowAllOrigins;

	@Bean
	public CorsConfigurationSource corsConfigurationSource() {

		CorsConfiguration configuration = new CorsConfiguration();

		List<String> origins = Arrays.stream(allowedOrigins.split(","))
				.map(String::trim)
				.filter(origin -> !origin.isBlank())
				.toList();

		if (allowAllOrigins || origins.isEmpty() || origins.contains("*")) {
			// Permite qualquer origem (qualquer IP de VPN, LAN, WAN ou domínio em produção) com credenciais
			configuration.setAllowedOriginPatterns(List.of("*"));
		} else {
			configuration.setAllowedOriginPatterns(origins.stream().distinct().toList());
		}

		configuration.setAllowedMethods(
				List.of(
						"GET",
						"POST",
						"PUT",
						"DELETE",
						"PATCH",
						"OPTIONS",
						"HEAD"
				)
		);

		configuration.setAllowedHeaders(List.of("*"));
		configuration.setExposedHeaders(List.of(
				"Authorization",
				"X-Correlation-Id",
				"X-Request-Id",
				"Retry-After",
				"X-RateLimit-Limit",
				"X-RateLimit-Remaining",
				"X-Server-Key-Id",
				"X-Server-Timestamp",
				"X-Server-Nonce",
				"X-Server-Body-Sha256",
				"X-Server-Sha256",
				"X-Server-Signature",
				"X-Server-Proof",
				"X-Client-Token-Required",
				"X-Security-Rehandshake-Required"
		));
		configuration.setAllowCredentials(true);
		configuration.setMaxAge(3600L);

		UrlBasedCorsConfigurationSource source =
				new UrlBasedCorsConfigurationSource();

		source.registerCorsConfiguration("/**", configuration);

		return source;
	}
}
