package com.ledgerflow.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

/**
 * Demo authentication for a simulated system: HTTP Basic + in-memory users.
 * Roles are enforced in the backend with @PreAuthorize, never only by hiding
 * UI elements. See docs/SECURITY.md.
 *
 * Demo credentials (change in production, use a real identity provider):
 *   operator / operator   -> OPERATOR         (writes)
 *   auditor  / auditor    -> AUDITOR          (read-only + exception resolution)
 *   merchant / merchant   -> MERCHANT_VIEWER   (read-only)
 */
@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
            .cors(c -> c.configurationSource(corsConfigurationSource()))
            .csrf(AbstractHttpConfigurer::disable) // stateless API, no browser session
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(a -> a
                .requestMatchers("/actuator/health").permitAll()
                .requestMatchers("/", "/index.html", "/login.html", "/console.html", "/app.js", "/styles.css", "/favicon.ico").permitAll()
                .requestMatchers("/api/v1/**").authenticated()
                .anyRequest().denyAll())
            .httpBasic(b -> {});
        return http.build();
    }

    /**
     * CORS for the LedgerFlow site and any other browser client.
     * Demo project with public demo credentials: any origin may call
     * /api/v1/** with the Authorization header. No cookies are used,
     * so credentials are not involved and a wildcard origin is safe here.
     * Tighten to the site's exact origin before any real use.
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(List.of("*"));
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setAllowCredentials(false);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/v1/**", config);
        return source;
    }

    @Bean
    public UserDetailsService userDetailsService(PasswordEncoder encoder) {
        return new InMemoryUserDetailsManager(
            User.withUsername("operator").password(encoder.encode("operator"))
                .roles("OPERATOR").build(),
            User.withUsername("auditor").password(encoder.encode("auditor"))
                .roles("AUDITOR").build(),
            User.withUsername("merchant").password(encoder.encode("merchant"))
                .roles("MERCHANT_VIEWER").build());
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
