package com.psc.core.identityaccess.internal.listener;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import org.apache.catalina.connector.Connector;
import org.junit.jupiter.api.Test;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;

/** The extra listeners use {@code server.address}: a loopback-only Core opens no other port. */
class ListenerAddressTest {

  @Test
  void anExtraListenerUsesTheAddressOfTheServer() throws Exception {
    TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory();
    factory.setAddress(InetAddress.getByName("127.0.0.1"));
    AdminListener admin = new AdminListener(0);
    admin.customize(factory);
    assertThat(factory.getAdditionalConnectors())
        .singleElement()
        .extracting(c -> c.getProperty("address"))
        .isEqualTo(InetAddress.getByName("127.0.0.1"));
  }

  @Test
  void withoutAnAddressItListensLikeTheServerOnAll() {
    Connector connector = new Connector();
    AdminListener.bindLike(new TomcatServletWebServerFactory(), connector);
    assertThat(connector.getProperty("address")).isNull();
  }
}
