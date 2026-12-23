package com.manthau.postservice.shared.config;

import com.manthau.postservice.shared.security.JwtAuthFilter;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthFilter jwtAuthFilter;

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http) {
        return http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // Before "/api/posts/{slug}", which would match it too.
                        .requestMatchers("/api/posts/mine").hasAnyRole("AUTHOR", "ADMIN")
                        .requestMatchers(HttpMethod.GET,
                                "/api/posts", "/api/posts/{slug}",
                                "/api/tags", "/api/tags/{slug}/posts",
                                "/api/categories", "/api/categories/{slug}/posts"
                        ).permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/internal/**").permitAll()
                        .requestMatchers("/actuator/health", "/actuator/info",
                                "/actuator/metrics/outbox.oldest.pending.age").permitAll()
                        // Everything that changes a post; the handlers also check who owns it.
                        .requestMatchers("/api/posts/**").hasAnyRole("AUTHOR", "ADMIN")
                        .requestMatchers("/api/admin/posts/**").hasAnyRole("EDITOR", "ADMIN")
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated()
                )
                .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }
}
