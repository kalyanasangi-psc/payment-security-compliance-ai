package com.psc.core.shared.persistence;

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
 * database's generation. A program also logs in with its AWS role, which may connect to one
 * instance only, named by AWS's own id. Neither tells databases inside one instance apart, so the
 * name of ours is fixed here.
 *
 * <p>{@code PSC_DB_URL} must be {@code
 * jdbc:postgresql://<address>:<port>/psc?sslmode=verify-full&sslrootcert=<file>}, with nothing left
 * out and nothing added. {@code cell} is the cell and environment, such as {@code psc-cell-1-dev}.
 */
public record AwsDatabase(
    String host, String cell, int generation, int port, String region, String rootCertificate) {

  private static final String NAME = "psc";

  /** Creates the password of one connection. */
  @FunctionalInterface
  public interface Tokens {
    String create(AwsDatabase database, String user) throws SQLException;
  }

  /** How connections are made. {@code transport} is empty except in tests. */
  public record Access(Tokens tokens, Map<String, String> transport) {

    /** Tokens are signed here, without a call to AWS, with the workload's own role. */
    public static Access workload() {
      return new Access(signed(AwsWorkload.credentials()), Map.of());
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

  public static AwsDatabase of(Map<String, String> env) {
    Matcher m = URL.matcher(AwsWorkload.required(env, "PSC_DB_URL"));
    if (!m.matches()) {
      throw new IllegalArgumentException(
          "PSC_DB_URL must name a cell's business database on AWS, with sslmode=verify-full and"
              + " sslrootcert");
    }
    return new AwsDatabase(
        m.group("host"),
        m.group("cell"),
        Integer.parseInt(m.group("generation")),
        Integer.parseInt(m.group("port")),
        m.group("region"),
        m.group("ca"));
  }

  public static Tokens signed(AwsCredentialsProvider credentials) {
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

  /** The generation goes up at every restore and is never used twice. */
  public boolean restored() {
    return generation > 1;
  }

  /**
   * The driver checks the certificate and the address before it sends the password. {@code
   * application} is the name under which the server's log lists the connection.
   */
  public Connection connect(
      String user, String password, String application, Map<String, String> transport)
      throws SQLException {
    return connect(NAME, properties(user, password, application, transport));
  }

  /**
   * For the administrator, who must run nobody else's code. The owner of a database can set where
   * names are looked up and could put a view or function of theirs before PostgreSQL's own; what
   * the client asks for wins over that. {@code first}: the database that every server of AWS starts
   * with, the only place from which ours can be created.
   */
  Connection administer(
      boolean first,
      String user,
      String password,
      String application,
      Map<String, String> transport)
      throws SQLException {
    Properties props = properties(user, password, application, transport);
    props.setProperty("options", "-c search_path=pg_catalog,pg_temp");
    return connect(first ? "postgres" : NAME, props);
  }

  private Connection connect(String database, Properties props) throws SQLException {
    return DriverManager.getConnection(
        "jdbc:postgresql://" + host + ":" + port + "/" + database, props);
  }

  Properties properties(
      String user, String password, String application, Map<String, String> transport) {
    if (!Set.of("socketFactory", "socketFactoryArg").containsAll(transport.keySet())) {
      throw new IllegalArgumentException("a transport may only lead to another socket");
    }
    Properties props = new Properties();
    transport.forEach(props::setProperty);
    props.setProperty("user", user);
    props.setProperty("password", password);
    props.setProperty("ApplicationName", application);
    props.setProperty("connectTimeout", "10");
    props.setProperty("socketTimeout", "300");
    props.setProperty("sslmode", "verify-full");
    props.setProperty("sslrootcert", rootCertificate);
    // Otherwise the driver could use Kerberos encryption, which checks no certificate.
    props.setProperty("gssEncMode", "disable");
    return props;
  }
}
