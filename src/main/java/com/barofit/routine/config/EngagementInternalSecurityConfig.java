package com.barofit.routine.config;

import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
public class EngagementInternalSecurityConfig {
  @Bean
  @Order(1)
  SecurityFilterChain engagementInternalSecurity(HttpSecurity http) throws Exception {
    http.securityMatcher("/internal/engagement-plans/**")
        .csrf(c -> c.disable())
        .authorizeHttpRequests(a -> a.anyRequest().permitAll());
    return http.build();
  }
}
