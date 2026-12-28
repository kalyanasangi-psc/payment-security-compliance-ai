package com.psc.core.shared.persistence;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.ContainerCredentialsProvider;

/** How our commands act on AWS: with the role of their workload, and at AWS's own addresses. */
public final class AwsWorkload {

  private static final Pattern PROXY = Pattern.compile("(?i)(http|https|all)_proxy");

  private static final Set<String> POD_IDENTITY =
      Set.of("http://169.254.170.23/v1/credentials", "http://[fd00:ec2::23]/v1/credentials");

  private AwsWorkload() {}

  /** The workload's role (EKS Pod Identity or an ECS task role); never keys from settings. */
  public static AwsCredentialsProvider credentials() {
    return ContainerCredentialsProvider.create();
  }

  /**
   * Settings by which the AWS library would send requests or the workload's token to another
   * address or a proxy, or take credentials from elsewhere. Of the credential addresses only those
   * of the EKS Pod Identity agent are accepted; ECS gives a path on its own fixed address.
   */
  public static void refuseOtherSources(Map<String, String> env, Iterable<String> properties) {
    for (Map.Entry<String, String> e : env.entrySet()) {
      boolean elsewhere =
          e.getKey().startsWith("AWS_ENDPOINT_URL")
              || e.getKey().equals("AWS_CONTAINER_SERVICE_ENDPOINT")
              || PROXY.matcher(e.getKey()).matches()
              || e.getKey().equals("AWS_CONTAINER_CREDENTIALS_FULL_URI")
                  && !POD_IDENTITY.contains(e.getValue())
              // Appended to the ECS address as it is: "@host" or ".host" would change the host.
              || e.getKey().equals("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI")
                  && !e.getValue().matches("/[A-Za-z0-9/_-]+");
      if (elsewhere) {
        throw new IllegalArgumentException(e.getKey() + " must not be set to this");
      }
    }
    for (String name : properties) {
      if (name.startsWith("aws.") || name.matches("(https?|socks)\\.?[pP]roxyHost")) {
        throw new IllegalArgumentException(name + " must not be set");
      }
    }
  }

  /** A setting that must be there. */
  public static String required(Map<String, String> env, String name) {
    String value = env.getOrDefault(name, "");
    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " is required");
    }
    return value;
  }
}
