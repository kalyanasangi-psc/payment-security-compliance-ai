package com.psc.core.support;

import java.net.URI;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * AWS emulator (motoserver/moto 5.2.7, Apache-2.0; pinned by digest), started once per JVM when a
 * test first needs it. It checks no permissions and is no proof of how AWS behaves.
 */
public final class Moto {

  private static final GenericContainer<?> CONTAINER =
      new GenericContainer<>(
              DockerImageName.parse(
                  "motoserver/moto@sha256:9d6a02f85c40484818cece7a5f54cb27ca4a5eabcfe395c8da1462dcd4997219"))
          .withExposedPorts(5000)
          .waitingFor(Wait.forHttp("/moto-api/").forPort(5000));

  static {
    CONTAINER.start();
  }

  private Moto() {}

  public static URI endpoint() {
    return URI.create("http://" + CONTAINER.getHost() + ":" + CONTAINER.getMappedPort(5000));
  }
}
