package com.psc.core.commercial.internal;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
class CommercialConfig implements WebMvcConfigurer {

  /** After the authorization (order 0), so that only permitted requests are counted. */
  private static final int LATER = 100;

  private final RequestLimiter limiter;
  private final RefusalAudit refusals;

  CommercialConfig(RequestLimiter limiter, RefusalAudit refusals) {
    this.limiter = limiter;
    this.refusals = refusals;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(limiter).order(LATER).excludePathPatterns("/error");
    registry.addInterceptor(refusals).order(LATER);
  }
}
