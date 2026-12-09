package com.psc.core.identityaccess.internal.listener;

import com.psc.core.identityaccess.OboCall;
import com.psc.core.shared.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/**
 * Supplies a tool handler's {@link OboCall} parameter from the verified token (bound by {@link
 * ToolSecurityConfig}); never from the request. Without one the request is unauthenticated.
 */
@Component
public class OboCallResolver implements HandlerMethodArgumentResolver {

  @Override
  public boolean supportsParameter(MethodParameter parameter) {
    return parameter.getParameterType() == OboCall.class;
  }

  @Override
  public OboCall resolveArgument(
      MethodParameter parameter,
      ModelAndViewContainer mavContainer,
      NativeWebRequest webRequest,
      WebDataBinderFactory binderFactory) {
    HttpServletRequest request = webRequest.getNativeRequest(HttpServletRequest.class);
    if (request == null) {
      throw ApiException.unauthorized();
    }
    return ToolListener.call(request).orElseThrow(ApiException::unauthorized);
  }
}
