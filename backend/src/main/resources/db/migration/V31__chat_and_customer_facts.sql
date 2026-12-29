-- Milestone M4, part 2: the chat of an assessment and the facts customers give about their environment
-- (ADR-0018 amendment 6). Only adds, so the earlier program runs with it.
--
-- Enforced here, independently of the Java code:
--   * Message texts, and the passages facts rest on, are stored encrypted and never change.
--   * A person writes only in their own name. The AI writes only through a running run of the same version.
--   * Who recorded a fact decides its label: a person declares it, the AI only infers it. Nobody can store an
--     AI value as a declaration. No value means unknown.
--   * An AI fact names its source: a message a person wrote in this chat, or evidence of this version.
--   * Nothing changes on a closed assessment version (gate 20).

CREATE TABLE chat_message (
  id           uuid PRIMARY KEY,
  seq          bigint GENERATED ALWAYS AS IDENTITY,
  tenant_id    uuid NOT NULL REFERENCES tenant (id),
  version_id   uuid NOT NULL,
  role         text NOT NULL CHECK (role IN ('person', 'assistant')),
  -- The fact a question of the assistant asks for ('components' asks which components there are).
  fact         text CHECK (fact ~ '^(components|(environment|component)\.[a-z][a-z0-9_]{0,63})$'),
  component    text CHECK (length(component) BETWEEN 1 AND 128),
  body         bytea NOT NULL CHECK (octet_length(body) BETWEEN 1 AND 65536),
  dlp_outcome  text NOT NULL CHECK (dlp_outcome IN ('clean', 'redacted')),
  author_id    uuid REFERENCES app_user (id),
  run_id       uuid,
  created_at   timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  CHECK ((role = 'person') = (author_id IS NOT NULL)),
  CHECK ((role = 'assistant') = (run_id IS NOT NULL)),
  CHECK (fact IS NULL OR role = 'assistant'),
  CHECK ((component IS NOT NULL) = coalesce(fact LIKE 'component.%', false)),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id),
  FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run (tenant_id, id)
);
CREATE INDEX chat_message_list ON chat_message (tenant_id, version_id, seq DESC);
-- Each question is asked once.
CREATE UNIQUE INDEX chat_message_question ON chat_message
  (tenant_id, version_id, fact, coalesce(component, '')) WHERE fact IS NOT NULL;

CREATE TABLE customer_fact (
  id                   uuid PRIMARY KEY,
  seq                  bigint GENERATED ALWAYS AS IDENTITY,
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  version_id           uuid NOT NULL,
  fact                 text NOT NULL CHECK (fact ~ '^(environment|component)\.[a-z][a-z0-9_]{0,63}$'),
  component            text CHECK (length(component) BETWEEN 1 AND 128),
  value                jsonb CHECK (value IS NULL OR jsonb_typeof(value) = 'boolean'
                         OR (jsonb_typeof(value) = 'number' AND value::text ~ '^(0|[1-9][0-9]{0,8})$')),
  label                text NOT NULL CHECK (label IN ('customer_declaration', 'ai_inference', 'unknown')),
  recorded_by          uuid REFERENCES app_user (id),
  run_id               uuid,
  message_id           uuid,
  evidence_version_id  uuid,
  page                 integer CHECK (page BETWEEN 1 AND 100000),
  quote                bytea CHECK (octet_length(quote) BETWEEN 1 AND 8192),
  created_at           timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, id),
  CHECK ((component IS NOT NULL) = (fact LIKE 'component.%')),
  CHECK ((value IS NULL) = (label = 'unknown')),
  CHECK ((recorded_by IS NULL) <> (run_id IS NULL)),
  CHECK (label <> 'customer_declaration' OR recorded_by IS NOT NULL),
  CHECK (label <> 'ai_inference' OR run_id IS NOT NULL),
  CHECK ((run_id IS NOT NULL) = (num_nonnulls(message_id, evidence_version_id) = 1)),
  CHECK ((run_id IS NOT NULL) = (quote IS NOT NULL)),
  CHECK ((evidence_version_id IS NOT NULL) = (page IS NOT NULL)),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id),
  FOREIGN KEY (tenant_id, run_id) REFERENCES agent_run (tenant_id, id),
  FOREIGN KEY (tenant_id, message_id) REFERENCES chat_message (tenant_id, id),
  FOREIGN KEY (tenant_id, evidence_version_id) REFERENCES evidence_version (tenant_id, id)
);
CREATE INDEX customer_fact_list ON customer_fact (tenant_id, version_id, seq);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['chat_message', 'customer_fact'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
    EXECUTE format('CREATE TRIGGER %I BEFORE INSERT OR UPDATE ON %I
      FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version()', t || '_closed_version', t);
    EXECUTE format('CREATE TRIGGER %I BEFORE UPDATE OR DELETE ON %I
      FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change()', t || '_append_only', t);
  END LOOP;
END $$;

CREATE FUNCTION check_chat_message_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.role = 'person'
     AND NEW.author_id IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  IF NEW.role = 'assistant' AND NOT EXISTS (SELECT 1 FROM agent_run r WHERE r.tenant_id = NEW.tenant_id
      AND r.id = NEW.run_id AND r.version_id = NEW.version_id AND r.status = 'running') THEN
    RAISE EXCEPTION 'psc:ai_record_run';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER chat_message_insert BEFORE INSERT ON chat_message
  FOR EACH ROW EXECUTE FUNCTION check_chat_message_insert();

CREATE FUNCTION check_customer_fact_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.run_id IS NULL THEN
    IF NEW.recorded_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
      RAISE EXCEPTION 'psc:actor_mismatch';
    END IF;
    RETURN NEW;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM agent_run r WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.run_id
      AND r.version_id = NEW.version_id AND r.status = 'running') THEN
    RAISE EXCEPTION 'psc:ai_record_run';
  END IF;
  IF NEW.message_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM chat_message m
      WHERE m.tenant_id = NEW.tenant_id AND m.id = NEW.message_id AND m.version_id = NEW.version_id
        AND m.role = 'person') THEN
    RAISE EXCEPTION 'psc:customer_fact_source';
  END IF;
  IF NEW.evidence_version_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM evidence_mapping m
      WHERE m.tenant_id = NEW.tenant_id AND m.evidence_version_id = NEW.evidence_version_id
        AND m.version_id = NEW.version_id) THEN
    RAISE EXCEPTION 'psc:customer_fact_source';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER customer_fact_insert BEFORE INSERT ON customer_fact
  FOR EACH ROW EXECUTE FUNCTION check_customer_fact_insert();

GRANT SELECT ON chat_message, customer_fact TO psc_app;
GRANT INSERT (id, tenant_id, version_id, role, fact, component, body, dlp_outcome, author_id, run_id)
  ON chat_message TO psc_app;
GRANT INSERT (id, tenant_id, version_id, fact, component, value, label, recorded_by, run_id, message_id,
  evidence_version_id, page, quote) ON customer_fact TO psc_app;
