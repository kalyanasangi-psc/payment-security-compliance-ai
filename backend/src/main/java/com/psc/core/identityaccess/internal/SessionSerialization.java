package com.psc.core.identityaccess.internal;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.UncheckedIOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.ConversionService;
import org.springframework.core.convert.support.GenericConversionService;
import org.springframework.core.serializer.support.SerializingConverter;

/**
 * Session attributes are Java-serialized by Spring Session JDBC. Deserialization is limited to an
 * allowlist of the classes Core stores (security context with {@link PscAuthentication}, CSRF
 * token, encrypted token bytes), so a tampered row cannot instantiate arbitrary classes.
 */
@Configuration
class SessionSerialization {

  static final String ALLOWLIST =
      "maxdepth=20;maxrefs=1000;maxbytes=65536;maxarray=65536;"
          + "java.lang.String;java.lang.Number;java.lang.Long;java.lang.Integer;java.lang.Boolean;"
          + "java.lang.Enum;java.util.UUID;java.time.Instant;java.time.Ser;"
          + "java.util.Collections$*;java.util.ImmutableCollections$*;java.util.CollSer;"
          + "java.util.ArrayList;java.util.HashSet;java.util.HashMap;java.util.LinkedHashMap;"
          + "org.springframework.security.core.context.SecurityContextImpl;"
          + "org.springframework.security.authentication.AbstractAuthenticationToken;"
          + "org.springframework.security.web.csrf.DefaultCsrfToken;"
          + "com.psc.core.identityaccess.internal.PscAuthentication;"
          + "[B;!*";

  private static final ObjectInputFilter FILTER = ObjectInputFilter.Config.createFilter(ALLOWLIST);

  @Bean("springSessionConversionService")
  ConversionService springSessionConversionService() {
    GenericConversionService conversion = new GenericConversionService();
    conversion.addConverter(Object.class, byte[].class, new SerializingConverter());
    conversion.addConverter(byte[].class, Object.class, SessionSerialization::deserialize);
    return conversion;
  }

  static Object deserialize(byte[] bytes) {
    try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
      in.setObjectInputFilter(FILTER);
      return in.readObject();
    } catch (IOException e) {
      throw new UncheckedIOException("session attribute rejected", e);
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException("session attribute rejected", e);
    }
  }
}
