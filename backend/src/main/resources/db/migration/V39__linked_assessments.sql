-- Milestone M9, part 1: linked assessments, common controls, shared evidence and hints that something needs
-- another look (FR-MULTI-02 to 04, FR-CONT-01 to 04, ADR-0035). Only adds, and widens the triggers of
-- evidence_mapping; "one standard per assessment" stays, so the earlier program runs with it.
--
-- Enforced here, independently of the Java code:
--   * The control library is platform data: written only by the pack operator, with two approvers who are not its
--     author, and never changed.
--   * Two assessments are linked only within one company, product and environment, and only for two standards.
--   * Evidence of one assessment is mapped to another only through an accepted offer, for the requirements and the
--     evidence version of that offer. An offer is accepted by a person who neither offered nor contributed the
--     evidence, after confirming scope, age, method and coverage.
--   * Withdrawing an accepted offer takes the mapping away while the assessment is open. The offer stays as the
--     record. A closed assessment keeps its mapping: its result never changes.
--   * A hint is found once per cause and never changes anything else.
--
-- Rollback: revert the program first. Shared mappings can stay: the earlier program reads them as evidence that
-- was checked, which it was. The new tables may stay unused.

-- ---------- Common control library ----------
CREATE TABLE control_library_version (
  id               uuid PRIMARY KEY,
  library_id       text NOT NULL CHECK (length(library_id) BETWEEN 1 AND 128),
  library_version  text NOT NULL CHECK (length(library_version) BETWEEN 5 AND 64),
  name             text NOT NULL CHECK (length(name) BETWEEN 1 AND 500),
  -- Invented content, only for invented standards.
  sample           boolean NOT NULL,
  sha256           text NOT NULL CHECK (sha256 ~ '^[a-f0-9]{64}$'),
  authored_by      text NOT NULL,
  approvers        text[] NOT NULL CHECK (cardinality(approvers) >= 2),
  state            text NOT NULL DEFAULT 'published' CHECK (state IN ('published', 'superseded')),
  installed_by     text NOT NULL,
  installed_at     timestamptz NOT NULL DEFAULT now(),
  UNIQUE (library_id, library_version),
  CHECK (NOT (authored_by = ANY (approvers)) AND NOT (installed_by = ANY (approvers || authored_by)))
);
-- One library is in use at a time.
CREATE UNIQUE INDEX control_library_in_use ON control_library_version ((true)) WHERE state = 'published';

CREATE TABLE control_mapping (
  library_version_id  uuid NOT NULL REFERENCES control_library_version (id),
  control_id          text NOT NULL CHECK (length(control_id) BETWEEN 1 AND 128),
  control_title       text NOT NULL CHECK (length(control_title) BETWEEN 1 AND 500),
  pack_id             text NOT NULL REFERENCES compliance_pack (pack_id),
  pack_versions       text NOT NULL CHECK (length(pack_versions) BETWEEN 1 AND 64),
  requirement_id      text NOT NULL,
  PRIMARY KEY (library_version_id, control_id, pack_id, pack_versions, requirement_id)
);

CREATE FUNCTION check_control_library() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.state <> 'published' OR NEW.installed_at <> now()
       OR (SELECT count(DISTINCT lower(a)) FROM unnest(NEW.approvers) AS a) <> cardinality(NEW.approvers) THEN
      RAISE EXCEPTION 'psc:control_library_invalid';
    END IF;
    RETURN NEW;
  END IF;
  IF NEW.state <> 'superseded' OR OLD.state <> 'published'
     OR (to_jsonb(NEW) - 'state') <> (to_jsonb(OLD) - 'state') THEN
    RAISE EXCEPTION 'psc:control_library_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER control_library_check BEFORE INSERT OR UPDATE ON control_library_version
  FOR EACH ROW EXECUTE FUNCTION check_control_library();
CREATE TRIGGER control_library_no_delete BEFORE DELETE ON control_library_version
  FOR EACH ROW EXECUTE FUNCTION reject_pack_change();
CREATE TRIGGER control_mapping_no_change BEFORE UPDATE OR DELETE ON control_mapping
  FOR EACH ROW EXECUTE FUNCTION reject_pack_change();
-- What was approved is complete once its installation is: nothing is added to it afterwards.
CREATE FUNCTION check_control_mapping() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM control_library_version l WHERE l.id = NEW.library_version_id
      AND l.state = 'published' AND l.installed_at = now()) THEN
    RAISE EXCEPTION 'psc:control_library_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER control_mapping_check BEFORE INSERT ON control_mapping
  FOR EACH ROW EXECUTE FUNCTION check_control_mapping();
GRANT SELECT ON control_library_version, control_mapping TO psc_app;
GRANT SELECT, INSERT ON control_library_version, control_mapping TO psc_pack_admin;
GRANT UPDATE (state) ON control_library_version TO psc_pack_admin;

CREATE OR REPLACE FUNCTION record_pack_operator_audit(p_action text, p_outcome text, p_details jsonb) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
BEGIN
  IF p_action NOT IN ('installPack', 'raiseAdvisory', 'withdrawPack', 'entitlePack',
                      'revokePackEntitlement', 'syncSourceRegister', 'installControlLibrary') THEN
    RAISE EXCEPTION 'not a pack operator action';
  END IF;
  INSERT INTO platform_audit_event (action, outcome, details) VALUES (p_action, p_outcome, p_details);
END $$;

-- ---------- Linked assessments ----------
CREATE TABLE assessment_link (
  tenant_id   uuid NOT NULL REFERENCES tenant (id),
  first_id    uuid NOT NULL,
  second_id   uuid NOT NULL,
  created_by  uuid NOT NULL REFERENCES app_user (id),
  created_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, first_id, second_id),
  FOREIGN KEY (tenant_id, first_id) REFERENCES assessment (tenant_id, id),
  FOREIGN KEY (tenant_id, second_id) REFERENCES assessment (tenant_id, id),
  CHECK (first_id < second_id)
);
CREATE INDEX assessment_link_second ON assessment_link (tenant_id, second_id);

CREATE FUNCTION check_assessment_link() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.created_by IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM assessment a
      JOIN assessment b ON b.tenant_id = a.tenant_id AND b.id = NEW.second_id
        AND b.product_id = a.product_id AND b.environment_id = a.environment_id
      JOIN assessment_version av ON av.tenant_id = a.tenant_id AND av.assessment_id = a.id
        AND av.version_no = a.current_version_no
      JOIN assessment_version bv ON bv.tenant_id = b.tenant_id AND bv.assessment_id = b.id
        AND bv.version_no = b.current_version_no
      JOIN assessment_pack ap ON ap.tenant_id = av.tenant_id AND ap.version_id = av.id
      JOIN assessment_pack bp ON bp.tenant_id = bv.tenant_id AND bp.version_id = bv.id
      JOIN pack_version x ON x.id = ap.pack_version_id
      JOIN pack_version y ON y.id = bp.pack_version_id AND y.pack_id <> x.pack_id
      WHERE a.tenant_id = NEW.tenant_id AND a.id = NEW.first_id) THEN
    RAISE EXCEPTION 'psc:assessment_link_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER assessment_link_check BEFORE INSERT ON assessment_link
  FOR EACH ROW EXECUTE FUNCTION check_assessment_link();
CREATE TRIGGER assessment_link_no_change BEFORE UPDATE ON assessment_link
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

CREATE FUNCTION assessments_linked(p_tenant uuid, p_one uuid, p_other uuid) RETURNS boolean
LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT EXISTS (SELECT 1 FROM assessment_link l WHERE l.tenant_id = p_tenant
    AND l.first_id = least(p_one, p_other) AND l.second_id = greatest(p_one, p_other))
$$;

-- Whether the library in use connects each of the requirements to one of the controls, for the version's own pack.
-- Which versions of the pack a mapping is meant for is checked by Core.
CREATE FUNCTION controls_connect(p_tenant uuid, p_version uuid, p_requirements text[], p_controls text[])
RETURNS boolean LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT NOT EXISTS (SELECT 1 FROM unnest(p_requirements) AS r (id) WHERE NOT EXISTS (
    SELECT 1 FROM control_library_version l
      JOIN control_mapping m ON m.library_version_id = l.id AND m.requirement_id = r.id
        AND m.control_id = ANY (p_controls)
      JOIN assessment_pack ap ON ap.tenant_id = p_tenant AND ap.version_id = p_version
      JOIN pack_version pv ON pv.id = ap.pack_version_id AND pv.pack_id = m.pack_id
      WHERE l.state = 'published'))
$$;

-- ---------- One request for several standards ----------
CREATE TABLE evidence_request_target (
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  request_id       uuid NOT NULL,
  assessment_id    uuid NOT NULL,
  version_id       uuid NOT NULL,
  definition_id    text NOT NULL CHECK (length(definition_id) BETWEEN 1 AND 128),
  requirement_ids  text[] NOT NULL CHECK (cardinality(requirement_ids) BETWEEN 1 AND 50),
  -- As the library in use said then.
  library_version_id uuid NOT NULL REFERENCES control_library_version (id),
  control_ids      text[] NOT NULL CHECK (cardinality(control_ids) BETWEEN 1 AND 50),
  PRIMARY KEY (tenant_id, request_id, version_id, definition_id),
  FOREIGN KEY (tenant_id, request_id) REFERENCES evidence_request (tenant_id, id),
  FOREIGN KEY (tenant_id, assessment_id, version_id) REFERENCES assessment_version (tenant_id, assessment_id, id)
);
CREATE FUNCTION check_evidence_request_target() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM evidence_request q WHERE q.tenant_id = NEW.tenant_id AND q.id = NEW.request_id
        AND q.created_at = now() AND assessments_linked(q.tenant_id, q.assessment_id, NEW.assessment_id))
     OR EXISTS (SELECT 1 FROM unnest(NEW.requirement_ids) AS r (id) WHERE NOT EXISTS (
        SELECT 1 FROM requirement_status s WHERE s.tenant_id = NEW.tenant_id
          AND s.version_id = NEW.version_id AND s.requirement_id = r.id)) THEN
    RAISE EXCEPTION 'psc:evidence_request_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_request_target_check BEFORE INSERT ON evidence_request_target
  FOR EACH ROW EXECUTE FUNCTION check_evidence_request_target();
CREATE TRIGGER evidence_request_target_closed_version BEFORE INSERT ON evidence_request_target
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER evidence_request_target_no_change BEFORE UPDATE OR DELETE ON evidence_request_target
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

-- ---------- Evidence offered to another standard ----------
CREATE TABLE evidence_share (
  id                    uuid PRIMARY KEY,
  tenant_id             uuid NOT NULL REFERENCES tenant (id),
  evidence_id           uuid NOT NULL,
  evidence_version_id   uuid NOT NULL,
  source_assessment_id  uuid NOT NULL,
  -- The assessment it is offered to.
  assessment_id         uuid NOT NULL,
  version_id            uuid NOT NULL,
  definition_id         text NOT NULL CHECK (length(definition_id) BETWEEN 1 AND 128),
  requirement_ids       text[] NOT NULL CHECK (cardinality(requirement_ids) BETWEEN 1 AND 50),
  -- The library the offer was made with; the one in use when it is accepted must still say so.
  library_version_id    uuid NOT NULL REFERENCES control_library_version (id),
  control_ids           text[] NOT NULL CHECK (cardinality(control_ids) BETWEEN 1 AND 50),
  status                text NOT NULL DEFAULT 'offered'
    CHECK (status IN ('offered', 'accepted', 'refused', 'withdrawn')),
  offered_by            uuid NOT NULL REFERENCES app_user (id),
  created_at            timestamptz NOT NULL DEFAULT now(),
  -- What the assessor confirmed for this standard. Refusing keeps what was not right.
  scope_fits            boolean,
  age_fits              boolean,
  method_fits           boolean,
  coverage_fits         boolean,
  comment               text CHECK (length(comment) BETWEEN 1 AND 2000),
  decided_by            uuid REFERENCES app_user (id),
  decided_at            timestamptz,
  withdrawn_by          uuid REFERENCES app_user (id),
  withdrawn_at          timestamptz,
  withdrawal_reason     text CHECK (length(withdrawal_reason) BETWEEN 1 AND 2000),
  -- Set by the trigger, under the lock of the version: its result rested on the evidence and stays.
  after_closure         boolean NOT NULL DEFAULT false,
  row_version           bigint NOT NULL DEFAULT 1,
  UNIQUE (tenant_id, id),
  FOREIGN KEY (tenant_id, evidence_id) REFERENCES evidence_record (tenant_id, id),
  FOREIGN KEY (tenant_id, evidence_version_id) REFERENCES evidence_version (tenant_id, id),
  FOREIGN KEY (tenant_id, source_assessment_id) REFERENCES assessment (tenant_id, id),
  FOREIGN KEY (tenant_id, assessment_id, version_id) REFERENCES assessment_version (tenant_id, assessment_id, id),
  CHECK (source_assessment_id <> assessment_id),
  CHECK (num_nonnulls(decided_by, decided_at, scope_fits, age_fits, method_fits, coverage_fits) IN (0, 6)),
  CHECK (num_nonnulls(withdrawn_by, withdrawn_at, withdrawal_reason) IN (0, 3)),
  CHECK (status <> 'offered' OR (decided_by IS NULL AND withdrawn_by IS NULL)),
  CHECK (status <> 'accepted' OR (decided_by IS NOT NULL AND withdrawn_by IS NULL
    AND scope_fits AND age_fits AND method_fits AND coverage_fits)),
  CHECK (status <> 'refused' OR (decided_by IS NOT NULL AND withdrawn_by IS NULL AND comment IS NOT NULL
    AND NOT (scope_fits AND age_fits AND method_fits AND coverage_fits))),
  CHECK (status <> 'withdrawn' OR withdrawn_by IS NOT NULL),
  CHECK (decided_by IS DISTINCT FROM offered_by)
);
CREATE UNIQUE INDEX evidence_share_one_open ON evidence_share
  (tenant_id, evidence_version_id, version_id, definition_id) WHERE status IN ('offered', 'accepted');
CREATE INDEX evidence_share_target ON evidence_share (tenant_id, assessment_id, created_at);
CREATE INDEX evidence_share_source ON evidence_share (tenant_id, source_assessment_id, created_at);
CREATE INDEX evidence_share_evidence ON evidence_share (tenant_id, evidence_id);

-- Whoever contributed evidence: uploaded or collected it, gave the access it came through, or planned the
-- collection or the test.
CREATE FUNCTION contributed_evidence(p_tenant uuid, p_evidence_version uuid, p_user uuid) RETURNS boolean
LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT took_part_in_test(p_tenant, p_evidence_version, p_user) OR EXISTS (SELECT 1 FROM evidence_version v
    JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id
    LEFT JOIN evidence_collection_job j ON j.tenant_id = u.tenant_id AND j.id = u.collection_job_id
    LEFT JOIN connection c ON c.tenant_id = j.tenant_id AND c.id = j.connection_id
    LEFT JOIN evidence_collection_plan p ON p.tenant_id = j.tenant_id AND p.id = j.plan_id
    WHERE v.tenant_id = p_tenant AND v.id = p_evidence_version
      AND (v.collected_by = p_user OR u.uploaded_by = p_user OR c.created_by = p_user OR p_user = ANY (p.planners)))
$$;

-- Whether answers to a definition about this evidence count for the requirement: the evidence belongs to it,
-- and evidence of another assessment was accepted for this very definition.
CREATE FUNCTION evidence_counts_for(p_tenant uuid, p_evidence_version uuid, p_version uuid, p_definition text,
  p_requirement text) RETURNS boolean LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT EXISTS (SELECT 1 FROM evidence_mapping m WHERE m.tenant_id = p_tenant
      AND m.evidence_version_id = p_evidence_version AND m.version_id = p_version AND m.requirement_id = p_requirement)
    AND (EXISTS (SELECT 1 FROM evidence_version e
        JOIN evidence_record r ON r.tenant_id = e.tenant_id AND r.id = e.evidence_id
        JOIN assessment_version v ON v.tenant_id = r.tenant_id AND v.assessment_id = r.assessment_id
        WHERE e.tenant_id = p_tenant AND e.id = p_evidence_version AND v.id = p_version)
      OR EXISTS (SELECT 1 FROM evidence_share s WHERE s.tenant_id = p_tenant
        AND s.evidence_version_id = p_evidence_version AND s.version_id = p_version
        AND s.definition_id = p_definition AND p_requirement = ANY (s.requirement_ids)
        -- What a closed assessment rested on stays as it was, whatever is withdrawn afterwards.
        AND (s.status = 'accepted' OR (s.status = 'withdrawn' AND s.decided_by IS NOT NULL
          AND s.after_closure))))
$$;

CREATE FUNCTION check_evidence_reading_definition() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM unnest(NEW.requirement_ids) AS r (id) WHERE NOT evidence_counts_for(NEW.tenant_id,
       NEW.evidence_version_id, NEW.version_id, NEW.definition_id, r.id)) THEN
    RAISE EXCEPTION 'psc:evidence_reading_invalid';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_reading_definition BEFORE INSERT ON evidence_reading
  FOR EACH ROW EXECUTE FUNCTION check_evidence_reading_definition();

CREATE FUNCTION check_evidence_share() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
DECLARE
  v_user uuid := nullif(current_setting('app.user_id', true), '')::uuid;
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.status <> 'offered' OR NEW.row_version <> 1 THEN
      RAISE EXCEPTION 'psc:evidence_share_invalid';
    END IF;
    -- Without a person the pipeline offers on, in the name of whoever asked for it or offered it before.
    IF v_user IS NOT NULL AND NEW.offered_by <> v_user THEN
      RAISE EXCEPTION 'psc:actor_mismatch';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM evidence_record r
          JOIN evidence_version v ON v.tenant_id = r.tenant_id AND v.evidence_id = r.id
            AND v.version_no = r.current_version_no
          WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.evidence_id AND v.id = NEW.evidence_version_id
            AND r.assessment_id = NEW.source_assessment_id)
       OR NOT assessments_linked(NEW.tenant_id, NEW.source_assessment_id, NEW.assessment_id)
       OR NOT EXISTS (SELECT 1 FROM control_library_version l
          WHERE l.id = NEW.library_version_id AND l.state = 'published')
       OR NOT controls_connect(NEW.tenant_id, NEW.version_id, NEW.requirement_ids, NEW.control_ids)
       OR EXISTS (SELECT 1 FROM unnest(NEW.requirement_ids) AS r (id) WHERE NOT EXISTS (
          SELECT 1 FROM requirement_status s WHERE s.tenant_id = NEW.tenant_id
            AND s.version_id = NEW.version_id AND s.requirement_id = r.id)) THEN
      RAISE EXCEPTION 'psc:evidence_share_invalid';
    END IF;
    RETURN NEW;
  END IF;
  IF NEW.row_version <> OLD.row_version + 1
     OR (to_jsonb(NEW) - ARRAY['status', 'row_version', 'scope_fits', 'age_fits', 'method_fits', 'coverage_fits',
           'comment', 'decided_by', 'decided_at', 'withdrawn_by', 'withdrawn_at', 'withdrawal_reason'])
        <> (to_jsonb(OLD) - ARRAY['status', 'row_version', 'scope_fits', 'age_fits', 'method_fits', 'coverage_fits',
           'comment', 'decided_by', 'decided_at', 'withdrawn_by', 'withdrawn_at', 'withdrawal_reason'])
     OR NOT ((OLD.status = 'offered' AND NEW.status IN ('accepted', 'refused', 'withdrawn'))
          OR (OLD.status = 'accepted' AND NEW.status = 'withdrawn')) THEN
    RAISE EXCEPTION 'psc:evidence_share_invalid';
  END IF;
  IF NEW.status = 'withdrawn' THEN
    IF NEW.withdrawn_by IS DISTINCT FROM v_user OR ROW (NEW.scope_fits, NEW.age_fits, NEW.method_fits,
         NEW.coverage_fits, NEW.comment, NEW.decided_by, NEW.decided_at) IS DISTINCT FROM ROW (OLD.scope_fits,
         OLD.age_fits, OLD.method_fits, OLD.coverage_fits, OLD.comment, OLD.decided_by, OLD.decided_at) THEN
      RAISE EXCEPTION 'psc:actor_mismatch';
    END IF;
    -- now() is when the transaction began; what counts is what happened first under the locks.
    PERFORM 1 FROM assessment_version v WHERE v.tenant_id = NEW.tenant_id AND v.id = NEW.version_id
      AND v.immutable_at IS NULL FOR SHARE;
    NEW.after_closure := NOT FOUND;
    NEW.withdrawn_at := clock_timestamp();
    RETURN NEW;
  END IF;
  NEW.decided_at := clock_timestamp();
  IF NEW.decided_by IS DISTINCT FROM v_user THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  IF contributed_evidence(NEW.tenant_id, NEW.evidence_version_id, NEW.decided_by) THEN
    RAISE EXCEPTION 'psc:evidence_share_own';
  END IF;
  PERFORM 1 FROM assessment_version v WHERE v.tenant_id = NEW.tenant_id AND v.id = NEW.version_id
    AND v.immutable_at IS NULL FOR SHARE;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:version_immutable';
  END IF;
  IF NEW.status = 'accepted'
     AND NOT controls_connect(NEW.tenant_id, NEW.version_id, NEW.requirement_ids, NEW.control_ids) THEN
    RAISE EXCEPTION 'psc:evidence_share_no_control';
  END IF;
  -- Only what still counts where it comes from, and only while the two belong together.
  IF NEW.status = 'accepted' AND NOT EXISTS (SELECT 1 FROM evidence_record r
        JOIN evidence_version v ON v.tenant_id = r.tenant_id AND v.evidence_id = r.id
          AND v.version_no = r.current_version_no
        WHERE r.tenant_id = NEW.tenant_id AND r.id = NEW.evidence_id AND v.id = NEW.evidence_version_id
          AND assessments_linked(NEW.tenant_id, NEW.source_assessment_id, NEW.assessment_id)) THEN
    RAISE EXCEPTION 'psc:evidence_share_outdated';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER evidence_share_check BEFORE INSERT OR UPDATE ON evidence_share
  FOR EACH ROW EXECUTE FUNCTION check_evidence_share();
CREATE TRIGGER evidence_share_closed_version BEFORE INSERT ON evidence_share
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER evidence_share_no_delete BEFORE DELETE ON evidence_share
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

-- As in V11 for an assessment's own files; for a file of another assessment only what was accepted.
CREATE OR REPLACE FUNCTION check_evidence_mapping_insert() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE
  v_upload evidence_upload%ROWTYPE;
BEGIN
  SELECT u.* INTO v_upload FROM evidence_version v
    JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id
    WHERE v.tenant_id = NEW.tenant_id AND v.id = NEW.evidence_version_id;
  IF v_upload.id IS NULL OR v_upload.stage <> 'accepted' THEN
    RAISE EXCEPTION 'psc:evidence_upload_mismatch';
  END IF;
  IF NEW.version_id = v_upload.version_id AND NEW.requirement_id = ANY (v_upload.requirement_ids) THEN
    RETURN NEW;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM evidence_share s WHERE s.tenant_id = NEW.tenant_id
      AND s.evidence_version_id = NEW.evidence_version_id AND s.version_id = NEW.version_id
      AND s.status = 'accepted' AND NEW.requirement_id = ANY (s.requirement_ids)) THEN
    RAISE EXCEPTION 'psc:evidence_upload_mismatch';
  END IF;
  RETURN NEW;
END $$;

-- A mapping goes only when the offer it came from was withdrawn, and never from a closed assessment.
CREATE FUNCTION check_evidence_mapping_delete() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM evidence_version v
        JOIN evidence_upload u ON u.tenant_id = v.tenant_id AND u.id = v.upload_id
        WHERE v.tenant_id = OLD.tenant_id AND v.id = OLD.evidence_version_id AND u.version_id = OLD.version_id)
     OR EXISTS (SELECT 1 FROM evidence_share s WHERE s.tenant_id = OLD.tenant_id
        AND s.evidence_version_id = OLD.evidence_version_id AND s.version_id = OLD.version_id
        AND s.status = 'accepted' AND OLD.requirement_id = ANY (s.requirement_ids))
     OR NOT EXISTS (SELECT 1 FROM assessment_version v WHERE v.tenant_id = OLD.tenant_id
        AND v.id = OLD.version_id AND v.immutable_at IS NULL) THEN
    RAISE EXCEPTION 'psc:append_only %', TG_TABLE_NAME;
  END IF;
  RETURN OLD;
END $$;
DROP TRIGGER evidence_mapping_append_only ON evidence_mapping;
CREATE TRIGGER evidence_mapping_append_only BEFORE UPDATE ON evidence_mapping
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();
CREATE TRIGGER evidence_mapping_delete BEFORE DELETE ON evidence_mapping
  FOR EACH ROW EXECUTE FUNCTION check_evidence_mapping_delete();
GRANT DELETE ON evidence_mapping TO psc_app;

-- The mapping follows the decision, so that neither can be forgotten.
CREATE FUNCTION settle_evidence_share() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.status = 'accepted' THEN
    INSERT INTO evidence_mapping (id, tenant_id, evidence_version_id, version_id, requirement_id)
      SELECT gen_random_uuid(), NEW.tenant_id, NEW.evidence_version_id, NEW.version_id, r.id
        FROM unnest(NEW.requirement_ids) AS r (id)
      ON CONFLICT (tenant_id, evidence_version_id, version_id, requirement_id) DO NOTHING;
    RETURN NULL;
  END IF;
  -- Serialised with the completion of the assessment, like every other change to it.
  PERFORM 1 FROM assessment_version v WHERE v.tenant_id = NEW.tenant_id AND v.id = NEW.version_id
    AND v.immutable_at IS NULL FOR SHARE;
  IF FOUND THEN
    DELETE FROM evidence_mapping m WHERE m.tenant_id = NEW.tenant_id
      AND m.evidence_version_id = NEW.evidence_version_id AND m.version_id = NEW.version_id
      AND m.requirement_id = ANY (NEW.requirement_ids)
      AND NOT EXISTS (SELECT 1 FROM evidence_share s WHERE s.tenant_id = m.tenant_id
        AND s.evidence_version_id = m.evidence_version_id AND s.version_id = m.version_id
        AND s.status = 'accepted' AND m.requirement_id = ANY (s.requirement_ids));
  END IF;
  RETURN NULL;
END $$;
CREATE TRIGGER evidence_share_settle_accepted AFTER UPDATE OF status ON evidence_share
  FOR EACH ROW WHEN (NEW.status = 'accepted') EXECUTE FUNCTION settle_evidence_share();
CREATE TRIGGER evidence_share_settle_withdrawn AFTER UPDATE OF status ON evidence_share
  FOR EACH ROW WHEN (OLD.status = 'accepted' AND NEW.status = 'withdrawn') EXECUTE FUNCTION settle_evidence_share();

-- Whoever let evidence of a linked assessment count here does not confirm a critical result that rests on it.
CREATE FUNCTION check_shared_evidence_judge() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM evidence_share s WHERE s.tenant_id = NEW.tenant_id AND s.version_id = NEW.version_id
      AND s.status = 'accepted' AND s.decided_by = NEW.verified_by
      AND NEW.requirement_id = ANY (s.requirement_ids)) THEN
    RAISE EXCEPTION 'psc:verification_own';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER verification_record_shared BEFORE INSERT ON verification_record
  FOR EACH ROW EXECUTE FUNCTION check_shared_evidence_judge();

-- The same file again: found by its fingerprint.
CREATE INDEX evidence_upload_fingerprint ON evidence_upload (tenant_id, received_sha256) WHERE stage = 'accepted';

-- ---------- Another look needed ----------
CREATE TABLE look_again (
  id               uuid PRIMARY KEY,
  tenant_id        uuid NOT NULL REFERENCES tenant (id),
  assessment_id    uuid NOT NULL,
  version_id       uuid NOT NULL,
  cause            text NOT NULL CHECK (cause IN ('evidence_expired', 'value_changed', 'standard_changed',
    'shared_evidence_changed')),
  -- What it is about: answers that expired, a collected evidence version, a pack version or an offer.
  subject_id       uuid NOT NULL,
  -- For a changed value: the questions it answers. One file can answer several.
  definition_id    text NOT NULL DEFAULT '' CHECK (length(definition_id) <= 128),
  requirement_ids  text[] NOT NULL CHECK (cardinality(requirement_ids) >= 1),
  found_at         timestamptz NOT NULL DEFAULT now(),
  UNIQUE (tenant_id, version_id, cause, subject_id, definition_id),
  FOREIGN KEY (tenant_id, assessment_id, version_id) REFERENCES assessment_version (tenant_id, assessment_id, id)
);
CREATE TRIGGER look_again_no_change BEFORE UPDATE OR DELETE ON look_again
  FOR EACH ROW EXECUTE FUNCTION reject_assessment_record_change();

-- When an assessment was last looked through.
CREATE TABLE assessment_watch (
  tenant_id      uuid NOT NULL REFERENCES tenant (id),
  assessment_id  uuid NOT NULL,
  looked_at      timestamptz NOT NULL,
  PRIMARY KEY (tenant_id, assessment_id),
  FOREIGN KEY (tenant_id, assessment_id) REFERENCES assessment (tenant_id, id)
);

DO $$
DECLARE t text;
BEGIN
  FOREACH t IN ARRAY ARRAY['assessment_link', 'evidence_request_target', 'evidence_share', 'look_again',
      'assessment_watch'] LOOP
    EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
    EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
    EXECUTE format($p$CREATE POLICY tenant_isolation ON %I
      USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
      WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)$p$, t);
  END LOOP;
END $$;
CREATE POLICY owner_assessment_watch ON assessment_watch TO psc_owner USING (true) WITH CHECK (true);

-- Every assessment is looked through once a day: this only announces it, in its own tenant. A cancelled one is not.
CREATE FUNCTION announce_assessment_watch(p_batch integer) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  r record;
  v_count integer := 0;
BEGIN
  FOR r IN
    SELECT a.tenant_id, a.id FROM assessment a
      JOIN tenant t ON t.id = a.tenant_id AND t.status = 'active'
      JOIN assessment_version v ON v.tenant_id = a.tenant_id AND v.assessment_id = a.id
        AND v.version_no = a.current_version_no AND v.lifecycle_state <> 'cancelled'
      LEFT JOIN assessment_watch w ON w.tenant_id = a.tenant_id AND w.assessment_id = a.id
    WHERE w.looked_at IS NULL OR w.looked_at < now() - interval '1 day'
    ORDER BY w.looked_at NULLS FIRST, a.id LIMIT least(greatest(p_batch, 1), 1000)
  LOOP
    INSERT INTO assessment_watch (tenant_id, assessment_id, looked_at) VALUES (r.tenant_id, r.id, now())
      ON CONFLICT (tenant_id, assessment_id) DO UPDATE SET looked_at = excluded.looked_at
        WHERE assessment_watch.looked_at < now() - interval '1 day';
    IF FOUND THEN
      PERFORM announce_event(r.tenant_id, 'assessment.watch_due', 'assessment', r.id, '[]'::jsonb);
      v_count := v_count + 1;
    END IF;
  END LOOP;
  RETURN v_count;
END $$;

REVOKE ALL ON FUNCTION announce_assessment_watch(integer) FROM PUBLIC;
REVOKE ALL ON FUNCTION assessments_linked(uuid, uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION contributed_evidence(uuid, uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION controls_connect(uuid, uuid, text[], text[]) FROM PUBLIC;
REVOKE ALL ON FUNCTION evidence_counts_for(uuid, uuid, uuid, text, text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION announce_assessment_watch(integer) TO psc_app;
GRANT EXECUTE ON FUNCTION assessments_linked(uuid, uuid, uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION contributed_evidence(uuid, uuid, uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION controls_connect(uuid, uuid, text[], text[]) TO psc_app;
GRANT EXECUTE ON FUNCTION evidence_counts_for(uuid, uuid, uuid, text, text) TO psc_app;

GRANT SELECT, DELETE ON assessment_link TO psc_app;
GRANT INSERT (tenant_id, first_id, second_id, created_by) ON assessment_link TO psc_app;
GRANT SELECT, INSERT ON evidence_request_target TO psc_app;
GRANT SELECT ON evidence_share, look_again TO psc_app;
GRANT INSERT (id, tenant_id, evidence_id, evidence_version_id, source_assessment_id, assessment_id, version_id,
  definition_id, requirement_ids, library_version_id, control_ids, offered_by) ON evidence_share TO psc_app;
GRANT UPDATE (status, scope_fits, age_fits, method_fits, coverage_fits, comment, decided_by, decided_at,
  withdrawn_by, withdrawn_at, withdrawal_reason, row_version) ON evidence_share TO psc_app;
GRANT INSERT (id, tenant_id, assessment_id, version_id, cause, subject_id, definition_id, requirement_ids) ON look_again TO psc_app;

-- ---------- Notices ----------
ALTER TABLE notification DROP CONSTRAINT notification_kind_check,
  ADD CONSTRAINT notification_kind_check CHECK (kind IN ('review_waiting', 'review_decided', 'evidence_requested',
    'file_refused', 'measure_assigned', 'ai_run_finished', 'ai_run_attention', 'due_soon', 'overdue',
    'key_suspended', 'recovery_requested', 'limit_near', 'limit_reached', 'connection_paused', 'look_again')),
  DROP CONSTRAINT notification_subject_kind_check,
  ADD CONSTRAINT notification_subject_kind_check CHECK (subject_kind IN ('review_task', 'evidence_request',
    'evidence_upload', 'remediation', 'agent_run', 'webauthn_credential', 'recovery_request', 'quota',
    'connection', 'assessment'));
ALTER TABLE notification_preference DROP CONSTRAINT notification_preference_kind_check,
  ADD CONSTRAINT notification_preference_kind_check CHECK (kind IN ('review_waiting', 'review_decided',
    'evidence_requested', 'file_refused', 'measure_assigned', 'ai_run_finished', 'ai_run_attention', 'due_soon',
    'overdue', 'limit_near', 'limit_reached', 'connection_paused', 'look_again'));
