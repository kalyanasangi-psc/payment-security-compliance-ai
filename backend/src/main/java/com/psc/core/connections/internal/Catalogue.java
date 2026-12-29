package com.psc.core.connections.internal;

import com.psc.core.shared.web.ApiException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * What can be connected and what the collector can read there; the collector knows the same
 * capabilities. Practice servers are the only addresses that may be on this machine or without TLS,
 * exist only in the {@code local} and {@code test} profiles, and are named one by one.
 */
@Component
class Catalogue {

  /**
   * @param scanResult results of a scanner (T3); otherwise settings read directly (T4)
   */
  record Capability(String capability, String title, String description, boolean scanResult) {}

  /** An address offered for a provider; null where the customer names their own. */
  record Provider(
      String provider,
      String title,
      String address,
      String practiceAddress,
      List<Capability> capabilities) {

    Provider {
      capabilities = List.copyOf(capabilities);
    }
  }

  /** An address that may be connected. */
  record Address(String baseUrl, boolean practice) {}

  static final String GITHUB = "github";
  static final String JENKINS = "jenkins";
  static final String GITHUB_API = "https://api.github.com";

  private static final Pattern REPOSITORY =
      Pattern.compile("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,38})/[A-Za-z0-9._-]{1,100}$");
  private static final Pattern FOLDER =
      Pattern.compile("^[A-Za-z0-9._ -]{1,80}(?:/[A-Za-z0-9._ -]{1,80}){0,5}$");
  private static final Pattern PRACTICE = Pattern.compile("^http://127\\.0\\.0\\.1:[0-9]{2,5}$");

  private final Map<String, Provider> providers = new LinkedHashMap<>();
  private final Map<String, Capability> capabilities = new LinkedHashMap<>();

  Catalogue(
      Environment environment,
      @Value("${psc.collection.practice.github:}") String github,
      @Value("${psc.collection.practice.jenkins:}") String jenkins) {
    boolean here = environment.acceptsProfiles(Profiles.of("local | test"));
    add(
        new Provider(
            GITHUB,
            "GitHub",
            GITHUB_API,
            practice(github, here),
            List.of(
                new Capability(
                    "github.branch_protection",
                    "Branch protection",
                    "Which rules protect the main branch",
                    false),
                new Capability(
                    "github.merged_changes",
                    "Reviews of merged changes",
                    "Whether somebody else approved the latest changes before they were merged",
                    false),
                new Capability(
                    "github.access",
                    "Access",
                    "How many people have which access, without their names",
                    false),
                new Capability(
                    "github.build_checks",
                    "Checks in the build",
                    "Which checks ran for the latest state and how they ended",
                    false),
                new Capability(
                    "github.security_alerts",
                    "Security alerts",
                    "Open alerts of the scanners that GitHub runs",
                    true))));
    add(
        new Provider(
            JENKINS,
            "Jenkins",
            null,
            practice(jenkins, here),
            List.of(
                new Capability(
                    "jenkins.jobs",
                    "Jobs and last runs",
                    "Jobs and how their last run ended",
                    false),
                new Capability(
                    "jenkins.steps",
                    "Steps of the build",
                    "The names of the steps in the last run of each job",
                    false))));
  }

  private static String practice(String address, boolean here) {
    if (address.isBlank()) {
      return null;
    }
    if (!here || !PRACTICE.matcher(address).matches()) {
      throw new IllegalStateException(
          "psc.collection.practice needs the local or test profile and http://127.0.0.1:<port>");
    }
    return address;
  }

  private void add(Provider p) {
    providers.put(p.provider(), p);
    p.capabilities().forEach(c -> capabilities.put(c.capability(), c));
  }

  List<Provider> all() {
    return List.copyOf(providers.values());
  }

  Optional<Capability> capability(String provider, String capability) {
    return Optional.ofNullable(capabilities.get(capability))
        .filter(c -> c.capability().startsWith(provider + "."));
  }

  /** The address to connect; the collector checks again where it leads before every request. */
  Address address(String provider, String baseUrl) {
    Provider p = providers.get(provider);
    if (p == null) {
      throw invalid("This kind of system cannot be connected");
    }
    if (baseUrl == null || baseUrl.equals(p.address())) {
      if (p.address() == null) {
        throw invalid("The address is missing");
      }
      return new Address(p.address(), false);
    }
    if (baseUrl.equals(p.practiceAddress())) {
      return new Address(baseUrl, true);
    }
    if (p.address() != null) {
      throw invalid("Only " + p.address() + " can be connected");
    }
    return new Address(https(baseUrl), false);
  }

  private static String https(String baseUrl) {
    URI uri;
    try {
      uri = new URI(baseUrl);
    } catch (java.net.URISyntaxException e) {
      throw invalid("The address is not valid");
    }
    if (!"https".equals(uri.getScheme())
        || uri.getHost() == null
        || uri.getRawUserInfo() != null
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null
        || !uri.normalize().equals(uri)) {
      throw invalid("The address must start with https:// and hold no user name or parameters");
    }
    return baseUrl.replaceAll("/+$", "");
  }

  static void checkResource(String provider, String resource) {
    Pattern form = GITHUB.equals(provider) ? REPOSITORY : FOLDER;
    boolean dots = List.of(resource.split("/")).stream().anyMatch(s -> s.strip().matches("\\.*"));
    if (!form.matcher(resource).matches() || dots) {
      throw invalid(
          GITHUB.equals(provider)
              ? "Name the repository as owner/name"
              : "Name the folder or job as in Jenkins, parts separated by /");
    }
  }

  static ApiException invalid(String detail) {
    return ApiException.badRequest("INVALID_REQUEST", detail);
  }
}
