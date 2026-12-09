package com.psc.core.identityaccess.internal;

import java.util.Map;

/**
 * Determines which federated identity provider authenticated the user. The tenant is then looked up
 * server-side from that IdP (ADR-0009); tenant, role and email claims are never trusted.
 */
interface IdpResolver {

  /** The IdP key for {@code identity_provider.idp_key}; empty string when the issuer is the IdP. */
  String idpKey(String issuer, Map<String, Object> claims);
}
