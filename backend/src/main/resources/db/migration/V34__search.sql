-- Milestone M5, part 2: search by words (FR-KNOW-01 to 04, 06, 07, ADR-0005 amendment 1). Only adds, so
-- the earlier program runs with it.
--
-- Enforced here, independently of the Java code:
--   * Cleaned evidence text lies in tables of its own per group of companies, and a company sees only its own.
--   * Guidance of packs is in a separate table that Core only reads. It comes only from an installed pack
--     whose licence permits the full text, and never changes.
--
-- Rollback (forward-only; a later migration would): drop the trigger, functions and tables. Everything in
-- them is a copy of what is stored elsewhere.

-- ---------- Evidence ----------
CREATE TABLE evidence_chunk (
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  evidence_version_id  uuid NOT NULL,
  seq                  integer NOT NULL CHECK (seq >= 1),
  assessment_id        uuid NOT NULL,
  evidence_id          uuid NOT NULL,
  -- As a person sees the text.
  page                 integer NOT NULL CHECK (page >= 1),
  text                 text NOT NULL CHECK (length(text) BETWEEN 1 AND 1200),
  words                tsvector NOT NULL GENERATED ALWAYS AS (to_tsvector('english', text)) STORED,
  PRIMARY KEY (tenant_id, evidence_version_id, seq),
  FOREIGN KEY (tenant_id, evidence_version_id) REFERENCES evidence_version (tenant_id, id),
  FOREIGN KEY (tenant_id, evidence_id) REFERENCES evidence_record (tenant_id, id)
) PARTITION BY HASH (tenant_id);
ALTER TABLE evidence_chunk ENABLE ROW LEVEL SECURITY;
ALTER TABLE evidence_chunk FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON evidence_chunk
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
-- The parts are reached through the table only (no grant); they are protected all the same.
DO $$
BEGIN
  FOR i IN 0..15 LOOP
    EXECUTE format('CREATE TABLE evidence_chunk_%s PARTITION OF evidence_chunk'
      ' FOR VALUES WITH (MODULUS 16, REMAINDER %s)', i, i);
    EXECUTE format('ALTER TABLE evidence_chunk_%s ENABLE ROW LEVEL SECURITY', i);
    EXECUTE format('ALTER TABLE evidence_chunk_%s FORCE ROW LEVEL SECURITY', i);
    EXECUTE format('CREATE POLICY tenant_isolation ON evidence_chunk_%s'
      ' USING (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid)'
      ' WITH CHECK (tenant_id = nullif(current_setting(''app.tenant_id'', true), '''')::uuid)', i);
    -- Keeps the words next to the text: they are read for every piece in reach.
    EXECUTE format('ALTER TABLE evidence_chunk_%s ALTER COLUMN words SET STORAGE MAIN', i);
  END LOOP;
END $$;
CREATE INDEX evidence_chunk_assessment ON evidence_chunk (tenant_id, assessment_id);
CREATE INDEX evidence_chunk_evidence ON evidence_chunk (tenant_id, evidence_id);
GRANT SELECT, DELETE ON evidence_chunk TO psc_app;
GRANT INSERT (tenant_id, evidence_version_id, seq, assessment_id, evidence_id, page, text)
  ON evidence_chunk TO psc_app;

-- Which versions can be searched. No pieces: the text cannot be shown, so it cannot be found either.
CREATE TABLE evidence_index (
  tenant_id            uuid NOT NULL REFERENCES tenant (id),
  evidence_version_id  uuid NOT NULL,
  -- Of the file the pieces were made from.
  sha256               text NOT NULL CHECK (sha256 ~ '^[a-f0-9]{64}$'),
  pieces               integer NOT NULL CHECK (pieces >= 0),
  indexed_at           timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, evidence_version_id),
  FOREIGN KEY (tenant_id, evidence_version_id) REFERENCES evidence_version (tenant_id, id)
);
ALTER TABLE evidence_index ENABLE ROW LEVEL SECURITY;
ALTER TABLE evidence_index FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON evidence_index
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
GRANT SELECT ON evidence_index TO psc_app;
GRANT INSERT (tenant_id, evidence_version_id, sha256, pieces) ON evidence_index TO psc_app;

-- Evidence whose current text is not indexed yet. What is still here after ten minutes, for example because the
-- file store was away for longer than an event is tried again, is announced once more by a job. In no fixed
-- order, so that files which can never be read do not keep others waiting. A list of its own, because the owner
-- of the job's function may not read evidence (gate 7).
CREATE TABLE evidence_index_due (
  tenant_id      uuid NOT NULL REFERENCES tenant (id),
  evidence_id    uuid NOT NULL,
  assessment_id  uuid NOT NULL,
  since          timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, evidence_id),
  FOREIGN KEY (tenant_id, evidence_id) REFERENCES evidence_record (tenant_id, id)
);
ALTER TABLE evidence_index_due ENABLE ROW LEVEL SECURITY;
ALTER TABLE evidence_index_due FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON evidence_index_due
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);
CREATE POLICY owner_read_index_due ON evidence_index_due FOR SELECT TO psc_owner USING (true);
GRANT SELECT, DELETE ON evidence_index_due TO psc_app;
GRANT INSERT (tenant_id, evidence_id, assessment_id, since) ON evidence_index_due TO psc_app;
GRANT UPDATE (since) ON evidence_index_due TO psc_app;
CREATE FUNCTION owe_evidence_index() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  INSERT INTO evidence_index_due (tenant_id, evidence_id, assessment_id, since)
    SELECT r.tenant_id, r.id, r.assessment_id, now() FROM evidence_record r
      WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.evidence_id
    ON CONFLICT (tenant_id, evidence_id) DO UPDATE SET since = excluded.since;
  RETURN NULL;
END $$;
CREATE TRIGGER evidence_version_owe_index AFTER INSERT ON evidence_version
  FOR EACH ROW EXECUTE FUNCTION owe_evidence_index();

-- Evidence there is already: announced again, and read by the consumer at the first start.
ALTER TABLE evidence_record NO FORCE ROW LEVEL SECURITY;
SELECT announce_event(tenant_id, 'evidence.updated', 'evidence_record', id,
  jsonb_build_array(assessment_id::text)) FROM evidence_record;
ALTER TABLE evidence_index_due NO FORCE ROW LEVEL SECURITY;
INSERT INTO evidence_index_due (tenant_id, evidence_id, assessment_id)
  SELECT tenant_id, id, assessment_id FROM evidence_record;
ALTER TABLE evidence_index_due FORCE ROW LEVEL SECURITY;
ALTER TABLE evidence_record FORCE ROW LEVEL SECURITY;

CREATE FUNCTION announce_unindexed_evidence(p_batch integer) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
  v_count integer := 0;
BEGIN
  FOR r IN
    SELECT d.tenant_id, d.evidence_id, d.assessment_id FROM evidence_index_due d
      JOIN tenant t ON t.id = d.tenant_id AND t.status = 'active'
    WHERE d.since < now() - interval '10 minutes'
    ORDER BY random() LIMIT least(greatest(p_batch, 1), 1000)
  LOOP
    PERFORM announce_event(r.tenant_id, 'evidence.updated', 'evidence_record', r.evidence_id,
      jsonb_build_array(r.assessment_id::text));
    v_count := v_count + 1;
  END LOOP;
  RETURN v_count;
END $$;
REVOKE ALL ON FUNCTION announce_unindexed_evidence(integer) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION announce_unindexed_evidence(integer) TO psc_app;

-- ---------- Guidance of packs ----------
CREATE TABLE knowledge_chunk (
  pack_version_id   uuid NOT NULL REFERENCES pack_version (id),
  document_id       text NOT NULL,
  section_id        text NOT NULL,
  document_title    text NOT NULL,
  document_version  text NOT NULL,
  source            text NOT NULL,
  heading           text NOT NULL,
  text              text NOT NULL,
  requirement_ids   text[] NOT NULL,
  words             tsvector NOT NULL GENERATED ALWAYS AS
    (setweight(to_tsvector('english', heading), 'A') || to_tsvector('english', text)) STORED,
  PRIMARY KEY (pack_version_id, document_id, section_id)
);
CREATE INDEX knowledge_chunk_words ON knowledge_chunk USING gin (words);
CREATE TRIGGER knowledge_chunk_immutable BEFORE UPDATE OR DELETE ON knowledge_chunk
  FOR EACH ROW EXECUTE FUNCTION reject_pack_change();
GRANT SELECT ON knowledge_chunk TO psc_app;

-- Filled when a pack is installed; whoever installs has no write access of their own.
CREATE FUNCTION index_knowledge_document() RETURNS trigger LANGUAGE plpgsql
SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pack_version v WHERE v.id = NEW.pack_version_id
                 AND (v.manifest -> 'licensing' -> 'fullTextPermitted') = 'true'::jsonb) THEN
    RAISE EXCEPTION 'the licence of this pack does not permit knowledge documents'
      USING ERRCODE = 'insufficient_privilege';
  END IF;
  INSERT INTO knowledge_chunk (pack_version_id, document_id, section_id, document_title,
      document_version, source, heading, text, requirement_ids)
    SELECT NEW.pack_version_id, NEW.content ->> 'documentId', s ->> 'sectionId',
      NEW.content ->> 'title', NEW.content ->> 'documentVersion', NEW.content ->> 'source',
      s ->> 'heading', s ->> 'text',
      ARRAY(SELECT jsonb_array_elements_text(coalesce(s -> 'requirementIds', '[]'::jsonb)))
    FROM jsonb_array_elements(NEW.content -> 'sections') s;
  RETURN NULL;
END $$;
REVOKE ALL ON FUNCTION index_knowledge_document() FROM PUBLIC;
CREATE TRIGGER pack_artefact_knowledge AFTER INSERT ON pack_artefact
  FOR EACH ROW WHEN (NEW.kind = 'knowledge-document') EXECUTE FUNCTION index_knowledge_document();
