package com.psc.core.audit.internal.merkle;

import com.psc.core.support.Containers;
import com.psc.core.support.TestCa;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import javax.net.SocketFactory;
import org.bouncycastle.asn1.x509.GeneralName;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * PostgreSQL with a certificate for the address of a cell's business database on AWS. The driver
 * checks it as it would there; only the socket leads to the container.
 */
final class RdsLikePostgres {

  static final String HOST =
      "psc-cell-1-dev-business-g1.abc123def456.eu-central-1.rds.amazonaws.com";

  /** The same server under the name that a restore gives. */
  static final String RESTORED = HOST.replace("-g1.", "-g2.");

  static final TestCa CA = TestCa.create("psc-test-rds");
  private static final int PORT = PostgreSQLContainer.POSTGRESQL_PORT;

  static final PostgreSQLContainer POSTGRES = container();

  static {
    POSTGRES.start();
  }

  private RdsLikePostgres() {}

  private static PostgreSQLContainer container() {
    try {
      Path dir = Files.createTempDirectory("psc-test-rds");
      TestCa.Pem pem =
          CA.server(HOST, new GeneralName(GeneralName.dNSName, RESTORED)).writePem(dir, "server");
      return new PostgreSQLContainer(
              DockerImageName.parse(Containers.POSTGRES.getDockerImageName())
                  .asCompatibleSubstituteFor("postgres"))
          .withCopyFileToContainer(
              MountableFile.forClasspathResource("db/init/00-roles.sql"),
              "/docker-entrypoint-initdb.d/00-roles.sql")
          .withCopyToContainer(
              Transferable.of(Files.readAllBytes(pem.certificate())), "/tls/server.crt")
          .withCopyToContainer(Transferable.of(Files.readAllBytes(pem.key())), "/tls/server.key")
          .withCopyToContainer(
              Transferable.of(
                  """
                  cp /tls/server.crt /tls/server.key "$PGDATA"
                  chmod 600 "$PGDATA/server.key"
                  echo "ssl = on" >> "$PGDATA/postgresql.conf"
                  """),
              "/docker-entrypoint-initdb.d/10-tls.sh");
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The address for the tests themselves, without a check of the certificate. */
  static String adminUrl(String db) {
    return "jdbc:postgresql://"
        + POSTGRES.getHost()
        + ":"
        + POSTGRES.getMappedPort(PORT)
        + "/"
        + db;
  }

  /** {@code PSC_DB_URL} as on AWS. */
  static String url(String host, String db, Path ca) {
    return "jdbc:postgresql://" + host + ":5432/" + db + "?sslmode=verify-full&sslrootcert=" + ca;
  }

  /** Leads every connection to {@code container}, whatever address it asks for. */
  static Map<String, String> transport(PostgreSQLContainer container) {
    return Map.of(
        "socketFactory",
        ToContainer.class.getName(),
        "socketFactoryArg",
        container.getHost() + ":" + container.getMappedPort(PORT));
  }

  /** The driver makes one by name. Its sockets are connected already, so it looks up no address. */
  public static final class ToContainer extends SocketFactory {
    private final String host;
    private final int port;

    public ToContainer(String address) {
      int colon = address.lastIndexOf(':');
      this.host = address.substring(0, colon);
      this.port = Integer.parseInt(address.substring(colon + 1));
    }

    @Override
    public Socket createSocket() throws IOException {
      return new Socket(host, port);
    }

    @Override
    public Socket createSocket(String h, int p) throws IOException {
      throw new UnknownHostException(h);
    }

    @Override
    public Socket createSocket(String h, int p, InetAddress l, int lp) throws IOException {
      throw new UnknownHostException(h);
    }

    @Override
    public Socket createSocket(InetAddress h, int p) throws IOException {
      throw new UnknownHostException();
    }

    @Override
    public Socket createSocket(InetAddress h, int p, InetAddress l, int lp) throws IOException {
      throw new UnknownHostException();
    }
  }
}
