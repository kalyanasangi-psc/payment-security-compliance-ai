package com.psc.core.identityaccess.internal.listener;

import com.psc.core.shared.security.PipelineIdentity;
import com.psc.core.shared.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/**
 * Supplies a pipeline handler's {@link PipelineIdentity} parameter from the verified client
 * certificate (bound by {@link PipelineSecurityConfig}); never from the request. Without one the
 * request is unauthenticated.
 */
@Component
public class PipelineIdentityResolver implements HandlerMethodArgumentResolver {

  @Override
  public boolean supportsParameter(MethodParameter parameter) {
    return parameter.getParameterType() == PipelineIdentity.class;
  }

  @Override
  public PipelineIdentity resolveArgument(
      MethodParameter parameter,
      ModelAndViewContainer mavContainer,
      NativeWebRequest webRequest,
      WebDataBinderFactory binderFactory) {
    HttpServletRequest request = webRequest.getNativeRequest(HttpServletRequest.class);
    if (request == null) {
      throw ApiException.unauthorized();
    }
    return PipelineListener.identity(request).orElseThrow(ApiException::unauthorized);
  }
}
