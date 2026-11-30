-- Increment 1.2: server-side BFF sessions (ADR-0028) and pending OIDC login requests.
-- Spring Session JDBC schema (spring-session-jdbc 4.2.0, schema-postgresql.sql), unchanged.
-- Session attributes hold only: security context (user, membership and tenant ids), CSRF token,
-- and IdP tokens encrypted with the envelope encryptor. No tenant data, no evidence.
CREATE TABLE SPRING_SESSION (
  PRIMARY_ID CHAR(36) NOT NULL,
  SESSION_ID CHAR(36) NOT NULL,
  CREATION_TIME BIGINT NOT NULL,
  LAST_ACCESS_TIME BIGINT NOT NULL,
  MAX_INACTIVE_INTERVAL INT NOT NULL,
  EXPIRY_TIME BIGINT NOT NULL,
  PRINCIPAL_NAME VARCHAR(100),
  CONSTRAINT SPRING_SESSION_PK PRIMARY KEY (PRIMARY_ID)
);
CREATE UNIQUE INDEX SPRING_SESSION_IX1 ON SPRING_SESSION (SESSION_ID);
CREATE INDEX SPRING_SESSION_IX2 ON SPRING_SESSION (EXPIRY_TIME);
CREATE INDEX SPRING_SESSION_IX3 ON SPRING_SESSION (PRINCIPAL_NAME);

CREATE TABLE SPRING_SESSION_ATTRIBUTES (
  SESSION_PRIMARY_ID CHAR(36) NOT NULL,
  ATTRIBUTE_NAME VARCHAR(200) NOT NULL,
  ATTRIBUTE_BYTES BYTEA NOT NULL,
  CONSTRAINT SPRING_SESSION_ATTRIBUTES_PK PRIMARY KEY (SESSION_PRIMARY_ID, ATTRIBUTE_NAME),
  CONSTRAINT SPRING_SESSION_ATTRIBUTES_FK FOREIGN KEY (SESSION_PRIMARY_ID)
    REFERENCES SPRING_SESSION (PRIMARY_ID) ON DELETE CASCADE
);

-- Pending authorization-code requests. The session cookie is SameSite=Strict and is not sent on
-- the cross-site redirect back from the IdP, so the request is looked up by a hash of the OAuth
-- state and bound to the browser by a separate short-lived SameSite=Lax cookie (hash stored here).
-- The payload (PKCE verifier, nonce) is encrypted; rows are single-use and expire after 10 minutes.
CREATE TABLE oauth_login_request (
  state_hash    text PRIMARY KEY,
  binding_hash  text NOT NULL,
  payload       bytea NOT NULL,
  expires_at    timestamptz NOT NULL
);
CREATE INDEX oauth_login_request_expiry ON oauth_login_request (expires_at);

GRANT SELECT, INSERT, UPDATE, DELETE ON SPRING_SESSION, SPRING_SESSION_ATTRIBUTES TO psc_app;
GRANT SELECT, INSERT, DELETE ON oauth_login_request TO psc_app;

-- Expired login requests are purged by a scheduled job in bounded batches (not on the request path).
CREATE FUNCTION purge_login_requests(p_batch integer) RETURNS integer
LANGUAGE sql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  WITH gone AS (
    DELETE FROM oauth_login_request WHERE state_hash IN (
      SELECT state_hash FROM oauth_login_request WHERE expires_at < now()
      LIMIT least(greatest(p_batch, 1), 10000))
    RETURNING 1)
  SELECT count(*)::integer FROM gone
$$;
REVOKE ALL ON FUNCTION purge_login_requests(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION purge_login_requests(integer) TO psc_app;
