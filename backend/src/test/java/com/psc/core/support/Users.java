package com.psc.core.support;

import com.psc.core.support.Fixtures.Tenant;
import java.net.http.HttpResponse;
import java.util.UUID;

/** Signs in a freshly invited synthetic user with the given roles. */
public final class Users {

  private Users() {}

  /** A signed-in browser and the user's subject. */
  public record SignedIn(Browser browser, String subject) {}

  public static SignedIn signIn(int port, Tenant tenant, String... roles) {
    String subject = "u-" + UUID.randomUUID();
    String email = subject + "@example.test";
    Fixtures.invite(tenant, email, "member", roles);
    Browser browser = new Browser(port);
    HttpResponse<String> done = browser.login(subject, Fixtures.claims(tenant, email, true));
    if (done.statusCode() != 302) {
      throw new IllegalStateException("sign-in failed: " + done.statusCode() + " " + done.body());
    }
    return new SignedIn(browser, subject);
  }
}
