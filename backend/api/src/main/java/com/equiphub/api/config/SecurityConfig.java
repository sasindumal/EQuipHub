package com.equiphub.api.config;

import org.springframework.security.authentication.AccountStatusUserDetailsChecker;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import com.equiphub.api.security.jwt.JwtAuthenticationEntryPoint;
import com.equiphub.api.security.jwt.JwtAuthenticationFilter;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.Arrays;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity(prePostEnabled = true, securedEnabled = true)
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final JwtAuthenticationEntryPoint jwtAuthenticationEntryPoint;
    private final UserDetailsService userDetailsService;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
            CorsConfigurationSource corsConfigurationSource) throws Exception {
        http
            .csrf(AbstractHttpConfigurer::disable)
            .cors(cors -> cors.configurationSource(corsConfigurationSource))
            .exceptionHandling(exception -> exception
            .authenticationEntryPoint(jwtAuthenticationEntryPoint))
            .sessionManagement(session -> session
            .sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            // Authorization rules (paths WITHOUT /api/v1 prefix)
            .authorizeHttpRequests(auth -> auth
                // ── Authenticated auth endpoints FIRST (before /auth/** wildcard) ──
                // /auth/refresh is public: it validates the (possibly expired) token itself
                .requestMatchers("/auth/me", "/auth/logout")
                    .authenticated()

                // ── Public endpoints - NO AUTHENTICATION REQUIRED ──
                .requestMatchers(
                    "/auth/**",
                    "/public/**",
                    "/swagger-ui/**",
                    "/swagger-ui.html",
                    "/v1/api-docs/**",
                    "/api-docs/**",
                    "/swagger-resources/**",
                    "/webjars/**",
                    "/actuator/health",
                    "/actuator/info"
                ).permitAll()

                .requestMatchers(
                "/auth/me",           // User profile endpoint
                "/auth/refresh",      // Token refresh
                "/auth/logout"
                ).authenticated()
                
                // OAuth2 endpoints (if used later)
                .requestMatchers("/oauth2/**", "/login/oauth2/**").permitAll()

                // ── Admin endpoints ──
                .requestMatchers("/admin/**").hasRole("SYSTEMADMIN")

                // ── Department Admin endpoints ──
                .requestMatchers("/department-admin/**")
                    .hasAnyRole("DEPARTMENTADMIN", "HEADOFDEPARTMENT", "SYSTEMADMIN")

                // ── Equipment write endpoints (manage) ──
                .requestMatchers("/equipment/manage/**")
                    .hasAnyRole("TECHNICALOFFICER", "DEPARTMENTADMIN", "SYSTEMADMIN")

                // ── Equipment read endpoints — all authenticated users (students need catalog access) ──
                .requestMatchers("/equipment/**").authenticated()

                // ── Requests — all authenticated users (controller @PreAuthorize handles fine-grained) ──
                .requestMatchers("/requests/**").authenticated()

                // ── Approvals — all authenticated (controller @PreAuthorize handles per-endpoint) ──
                .requestMatchers("/approvals/**").authenticated()

                // ── User management ──
                .requestMatchers("/users/**").authenticated()

                // ── Penalties ──
                .requestMatchers("/penalties/**").authenticated()

                // ── Inspections ──
                .requestMatchers("/inspections/**").authenticated()

                // All other requests require authentication
                .anyRequest().authenticated()
            )
            .authenticationProvider(authenticationProvider())
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    @Bean
    public AuthenticationProvider authenticationProvider() {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider();
        provider.setUserDetailsService(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder());
        // Check the password first: a suspended account is reported only to someone who knows it
        provider.setPreAuthenticationChecks(user -> { });
        provider.setPostAuthenticationChecks(new AccountStatusUserDetailsChecker());
        return provider;
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration config) throws Exception {
        return config.getAuthenticationManager();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12); // strength 12 for production
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource(
            @Value("${cors.allowed-origins}") List<String> allowedOrigins) {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(allowedOrigins);
        configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"));
        configuration.setAllowedHeaders(Arrays.asList("*"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);
        configuration.validateAllowCredentials(); // "*" is not allowed here: fail at startup, not on every request
        
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
