package ke.chamacore.config

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.http.HttpMethod
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter
import org.springframework.security.web.util.matcher.RequestMatcher

@Configuration
class SecurityConfig {
    /**
     * Health probes and metrics on the management port. That port is never published:
     * not by docker-compose and not by the Container Apps ingress (which targets 8080),
     * so only the platform's probes and the in-cluster scraper can reach it.
     */
    @Bean
    @Order(1)
    fun managementChain(http: HttpSecurity, @Value("\${management.server.port}") port: Int): SecurityFilterChain {
        http
            .securityMatcher(RequestMatcher { it.localPort == port })
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests { it.requestMatchers("/actuator/health/**", "/actuator/info", "/actuator/prometheus").permitAll().anyRequest().denyAll() }
        return http.build()
    }

    @Bean
    @Order(2)
    fun filterChain(http: HttpSecurity): SecurityFilterChain {
        http
            // Stateless bearer-token API: no cookies, so no CSRF exposure.
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests {
                it
                    // Safaricom cannot send a bearer token; these endpoints check a secret
                    // path token and the caller's address instead (MpesaController).
                    .requestMatchers(HttpMethod.POST, "/mpesa/c2b/*/validation", "/mpesa/c2b/*/confirmation").permitAll()
                    .requestMatchers("/api/**").authenticated()
                    .anyRequest().denyAll()
            }
            .oauth2ResourceServer { it.jwt { } }
            .headers {
                it.contentSecurityPolicy { csp -> csp.policyDirectives("default-src 'none'; frame-ancestors 'none'") }
                it.referrerPolicy { rp -> rp.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER) }
            }
        return http.build()
    }
}
