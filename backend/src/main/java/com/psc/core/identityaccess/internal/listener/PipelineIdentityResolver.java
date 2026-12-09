package com.psc.core.identityaccess.internal.listener;

import com.psc.core.shared.security.PipelineCaller;
import com.psc.core.shared.security.PipelineIdentity;
import com.psc.core.shared.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.core.MethodParameter;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/**
 * Supplies a pipeline handler's {@link PipelineCaller} (or bare {@link PipelineIdentity}) parameter
 * from the verified client certificate: the identity bound by {@link PipelineSecurityConfig} and
 * the SHA-256 fingerprint of the TLS session's leaf certificate. Never from the request; without
 * them the request is unauthenticated.
 */
@Component
public class PipelineIdentityResolver implements HandlerMethodArgumentResolver {

  private static final String CERTIFICATES = "jakarta.servlet.request.X509Certificate";

  @Override
  public boolean supportsParameter(MethodParameter parameter) {
    Class<?> type = parameter.getParameterType();
    return type == PipelineIdentity.class || type == PipelineCaller.class;
  }

  @Override
  public Object resolveArgument(
      MethodParameter parameter,
      ModelAndViewContainer mavContainer,
      NativeWebRequest webRequest,
      WebDataBinderFactory binderFactory) {
    HttpServletRequest request = webRequest.getNativeRequest(HttpServletRequest.class);
    if (request == null) {
      throw ApiException.unauthorized();
    }
    PipelineIdentity identity =
        PipelineListener.identity(request).orElseThrow(ApiException::unauthorized);
    if (parameter.getParameterType() == PipelineIdentity.class) {
      return identity;
    }
    return new PipelineCaller(
        identity, fingerprint(request).orElseThrow(ApiException::unauthorized));
  }

  /** SHA-256 of the leaf certificate of this request's TLS session, if one was presented. */
  private static Optional<String> fingerprint(HttpServletRequest request) {
    if (!(request.getAttribute(CERTIFICATES) instanceof X509Certificate[] chain)
        || chain.length == 0) {
      return Optional.empty();
    }
    try {
      return Optional.of(
          HexFormat.of()
              .formatHex(MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded())));
    } catch (GeneralSecurityException e) {
      return Optional.empty();
    }
  }
}
