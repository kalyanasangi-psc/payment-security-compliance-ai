package com.psc.core.agentrun.internal;

import com.psc.core.support.TestCa;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;

/**
 * A stand-in for the AI service's runtime API in tests: JDK {@code HttpsServer} on loopback, TLS
 * 1.3, a client certificate required and verified against {@code clientCa}. Each request is
 * recorded and answered by a scripted function.
 */
final class AiServiceStub implements AutoCloseable {

  /** A recorded request: method, path, body and the verified client certificate subject. */
  record Received(String method, String path, String contentType, String body, String client) {}

  /**
   * A scripted answer. {@code delayMillis} sleeps before the headers; {@code bodyDelayMillis} sends
   * the headers and the first byte, then sleeps before the rest (a slow body).
   */
  record Answer(
      int status, String contentType, String body, long delayMillis, long bodyDelayMillis) {

    Answer(int status, String contentType, String body, long delayMillis) {
      this(status, contentType, body, delayMillis, 0);
    }

    static Answer json(int status, String body) {
      return new Answer(status, "application/json", body, 0);
    }
  }

  private final HttpsServer server;
  private final ExecutorService executor = Executors.newCachedThreadPool();
  private final List<Received> received = new CopyOnWriteArrayList<>();
  private volatile Function<Received, Answer> script;

  AiServiceStub(TestCa.Issued serverIdentity, TestCa clientCa) {
    this(serverIdentity, clientCa, "TLSv1.3");
  }

  /** A stub that speaks only {@code protocol} (for example TLSv1.2, which Core must refuse). */
  AiServiceStub(TestCa.Issued serverIdentity, TestCa clientCa, String protocol) {
    try {
      server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
      SSLContext context = serverContext(serverIdentity, clientCa);
      server.setHttpsConfigurator(
          new HttpsConfigurator(context) {
            @Override
            public void configure(HttpsParameters params) {
              SSLParameters ssl = context.getDefaultSSLParameters();
              ssl.setProtocols(new String[] {protocol});
              ssl.setNeedClientAuth(true);
              params.setSSLParameters(ssl);
            }
          });
      server.createContext("/", this::handle);
      server.setExecutor(executor);
      server.start();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    // Default: accept, echoing the thread id from the path or the body.
    script =
        r -> Answer.json(202, "{\"threadId\":\"" + threadOf(r) + "\",\"status\":\"accepted\"}");
  }

  /** {@code https://localhost:<port>} (the server certificate names localhost). */
  URI url() {
    return URI.create("https://localhost:" + server.getAddress().getPort());
  }

  void answer(Function<Received, Answer> value) {
    this.script = value;
  }

  List<Received> received() {
    return List.copyOf(received);
  }

  /** The thread id a request is about: from the path, else from the start body. */
  static String threadOf(Received request) {
    String[] parts = request.path().split("/");
    if (parts.length >= 5) {
      return parts[3];
    }
    int at = request.body().indexOf("\"threadId\":\"");
    return at < 0 ? "" : request.body().substring(at + 12, at + 12 + 36);
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      String client = "";
      if (exchange instanceof HttpsExchange https
          && https.getSSLSession().getPeerCertificates()[0] instanceof X509Certificate leaf) {
        client = leaf.getSubjectX500Principal().getName();
      }
      Received request =
          new Received(
              exchange.getRequestMethod(),
              exchange.getRequestURI().getRawPath(),
              exchange.getRequestHeaders().getFirst("Content-Type"),
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
              client);
      received.add(request);
      Answer answer = script.apply(request);
      if (answer.delayMillis() > 0) {
        try {
          Thread.sleep(answer.delayMillis());
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          return;
        }
      }
      byte[] body = answer.body().getBytes(StandardCharsets.UTF_8);
      if (answer.contentType() != null) {
        exchange.getResponseHeaders().set("Content-Type", answer.contentType());
      }
      exchange.sendResponseHeaders(answer.status(), body.length == 0 ? -1 : body.length);
      if (body.length > 0) {
        try (OutputStream out = exchange.getResponseBody()) {
          if (answer.bodyDelayMillis() > 0) {
            out.write(body, 0, 1);
            out.flush();
            Thread.sleep(answer.bodyDelayMillis());
            out.write(body, 1, body.length - 1);
          } else {
            out.write(body);
          }
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    } catch (IOException e) {
      // The client went away (a timeout test); nothing to answer.
    }
  }

  private static SSLContext serverContext(TestCa.Issued identity, TestCa clientCa) {
    try {
      KeyManagerFactory keys = KeyManagerFactory.getInstance("PKIX");
      keys.init(identity.keyStore(), TestCa.STORE_PASSWORD.toCharArray());
      KeyStore trust = KeyStore.getInstance("PKCS12");
      trust.load(null, null);
      trust.setCertificateEntry("ca", clientCa.certificate());
      TrustManagerFactory trusts = TrustManagerFactory.getInstance("PKIX");
      trusts.init(trust);
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(keys.getKeyManagers(), trusts.getTrustManagers(), null);
      return context;
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void close() {
    server.stop(0);
    executor.shutdownNow();
  }
}
