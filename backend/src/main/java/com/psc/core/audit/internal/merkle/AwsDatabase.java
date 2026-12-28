package com.psc.core.audit.internal.merkle;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rds.RdsUtilities;

/**
 * The business database of a cell on AWS, and how a program knows that it talks to this one
 * (ADR-0017 amendment 6). The server's certificate must carry the address, whose name holds the
 * database's generation. The batcher also logs in with its AWS role, which may connect to one
 * instance only, named by AWS's own id. Neither tells databases inside one instance apart, so the
 * name of ours is fixed here.
 *
 * <p>{@code PSC_DB_URL} must be {@code
 * jdbc:postgresql://<address>:<port>/psc?sslmode=verify-full&sslrootcert=<file>}, with nothing left
 * out and nothing added. {@code cell} is the cell and environment, such as {@code psc-cell-1-dev}.
 */
record AwsDatabase(
    String host, String cell, int generation, int port, String region, String rootCertificate)
    implements AuditBatcher.Identity {

  private static final String NAME = "psc";

  /** Creates the password of one connection. */
  @FunctionalInterface
  interface Tokens {
    String create(AwsDatabase database, String user) throws SQLException;
  }

  /** How connections are made. {@code transport} is empty except in tests. */
  record Access(Tokens tokens, Map<String, String> transport) {

    /** Tokens are signed here, without a call to AWS, with the workload's own role. */
    static Access workload() {
      return new Access(signed(AnchorStores.credentials()), Map.of());
    }
  }

  private static final Pattern URL =
      Pattern.compile(
          "jdbc:postgresql://"
              + "(?<host>(?<cell>psc-cell-[1-9]\\d{0,2}-(dev|staging|prod))"
              + "-business-g(?<generation>[1-9]\\d?)"
              + "\\.[a-z0-9]+\\.(?<region>[a-z]{2}(-[a-z]+)+-\\d)\\.rds\\.amazonaws\\.com)"
              + ":(?<port>[1-9]\\d{0,4})/"
              + NAME
              + "\\?sslmode=verify-full&sslrootcert=(?<ca>/[A-Za-z0-9._/-]+)");

  static AwsDatabase of(Map<String, String> env) {
    Matcher m = URL.matcher(AnchorStores.required(env, "PSC_DB_URL"));
    if (!m.matches()) {
      throw new IllegalArgumentException(
          "PSC_DB_URL must name a cell's business database on AWS, with sslmode=verify-full and"
              + " sslrootcert");
    }
    // One role or setting given wrongly must not lead one cell's records into another's archive.
    if (!AnchorStores.required(env, AnchorStores.BUCKET)
        .startsWith(m.group("cell") + "-audit-anchors-")) {
      throw new IllegalArgumentException(
          AnchorStores.BUCKET + " must be of the same cell and environment as PSC_DB_URL");
    }
    return new AwsDatabase(
        m.group("host"),
        m.group("cell"),
        Integer.parseInt(m.group("generation")),
        Integer.parseInt(m.group("port")),
        m.group("region"),
        m.group("ca"));
  }

  static Tokens signed(AwsCredentialsProvider credentials) {
    return (database, user) -> {
      try {
        return RdsUtilities.builder()
            .region(Region.of(database.region()))
            .credentialsProvider(credentials)
            .build()
            .generateAuthenticationToken(
                b -> b.hostname(database.host()).port(database.port()).username(user));
      } catch (SdkException e) {
        throw new SQLException("no login token for the database", e);
      }
    };
  }

  @Override
  public String of(Connection c) {
    return host;
  }

  /** The generation goes up at every restore and is never used twice. */
  @Override
  public boolean restored() {
    return generation > 1;
  }

  /** The driver checks the certificate and the address before it sends the password. */
  Connection connect(String user, String password, Map<String, String> transport)
      throws SQLException {
    return DriverManager.getConnection(
        "jdbc:postgresql://" + host + ":" + port + "/" + NAME,
        properties(user, password, transport));
  }

  Properties properties(String user, String password, Map<String, String> transport) {
    if (!Set.of("socketFactory", "socketFactoryArg").containsAll(transport.keySet())) {
      throw new IllegalArgumentException("a transport may only lead to another socket");
    }
    Properties props = AuditBatchJob.properties(user, password);
    transport.forEach(props::setProperty);
    props.setProperty("sslmode", "verify-full");
    props.setProperty("sslrootcert", rootCertificate);
    // Otherwise the driver could use Kerberos encryption, which checks no certificate.
    props.setProperty("gssEncMode", "disable");
    return props;
  }
}
