package com.psc.core.identityaccess.internal;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Registers the authorization interceptor and shared infrastructure beans. */
@Configuration
class IdentityConfig implements WebMvcConfigurer {

  private final AuthorizationInterceptor authorization;

  IdentityConfig(AuthorizationInterceptor authorization) {
    this.authorization = authorization;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(authorization).excludePathPatterns("/error");
  }

  @Bean
  static Clock clock() {
    return Clock.systemUTC();
  }
}
