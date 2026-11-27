package com.premisave.listing.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

/**
 * Explicit CORS configuration source, wired into SecurityConfig.
 *
 * Previously, SecurityConfig called `.cors(cors -> cors.configure(http))`
 * with no CorsConfigurationSource bean registered anywhere in the app —
 * meaning CORS behavior was ambiguous rather than deliberately set. This
 * defines it explicitly against cors.allowed-origins (falling back to
 * frontend.url for a single-origin dev/local setup).
 */
@Configuration
public class CorsConfig {

    @Value("${cors.allowed-origins:${frontend.url:http://localhost:3000}}")
    private String allowedOrigins;

    @Bean
    CorsConfigurationSource corsConfigurationSource() {
        // Built for every request, so changed web origins apply at once.
        return request -> {
            CorsConfiguration configuration = new CorsConfiguration();

            List<String> origins = Arrays.stream(allowedOrigins.split(","))
                    .map(String::trim)
                    .filter(origin -> !origin.isEmpty())
                    .toList();

            configuration.setAllowedOrigins(origins);
            configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"));
            configuration.setAllowedHeaders(List.of("Authorization", "Content-Type", "X-API-Key"));
            configuration.setAllowCredentials(true);
            configuration.setMaxAge(3600L);
            return configuration;
        };
    }
}