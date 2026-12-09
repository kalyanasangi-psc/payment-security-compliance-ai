package com.psc.core.identityaccess.internal;

import com.psc.core.identityaccess.internal.listener.OboCallResolver;
import com.psc.core.identityaccess.internal.listener.PipelineIdentityResolver;
import java.time.Clock;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Registers the authorization interceptor, the pipeline identity and OBO call resolvers and shared
 * beans.
 */
@Configuration
class IdentityConfig implements WebMvcConfigurer {

  private final AuthorizationInterceptor authorization;
  private final PipelineIdentityResolver pipelineIdentity;
  private final OboCallResolver oboCall;

  IdentityConfig(
      AuthorizationInterceptor authorization,
      PipelineIdentityResolver pipelineIdentity,
      OboCallResolver oboCall) {
    this.authorization = authorization;
    this.pipelineIdentity = pipelineIdentity;
    this.oboCall = oboCall;
  }

  @Override
  public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
    resolvers.add(pipelineIdentity);
    resolvers.add(oboCall);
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
