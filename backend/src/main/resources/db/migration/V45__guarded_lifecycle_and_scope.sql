-- Milestone P1, question Z7 (ADR-0025 section 2, FR-GRD-06): the lifecycle of an assessment and its scope decisions
-- change only through the transition service, as the status of requirements does since V5.
--
-- Until now the program checked these changes itself and wrote the rows directly. From here on psc_app cannot: it calls
-- the functions below, which check the change again and write its history with it.
-- The earlier program can read after this migration, but not change a lifecycle or a scope decision; start the new one
-- right after it. Going back: grant INSERT and UPDATE again as in V5.
--
-- Existing rows: what is over stays as it is, except that an unclosed version that is not the current one is closed. In
-- versions that go on, a profile that waits for its confirmation and every approved exclusion are put to a person again;
-- each company's audit trail says so. Going back does not bring these approvals back, and what the earlier program
-- approves afterwards does not count once the functions are used again. How many there will be, as a superuser before:
--   SELECT s.tenant_id, count(*) FROM psc.scope_decision s JOIN psc.assessment_version v ON v.id = s.version_id
--     WHERE s.approval_state = 'accepted' AND v.immutable_at IS NULL GROUP BY 1;
--   SELECT tenant_id, count(*) FROM psc.assessment_version
--     WHERE lifecycle_state = 'profile_confirmation' AND immutable_at IS NULL GROUP BY 1;

-- The program makes only the first version of an assessment, and it starts at the beginning and open. Every later one
-- comes from create_next_assessment_version, which alone says which version is the current one.
ALTER TABLE assessment_version ALTER COLUMN lifecycle_state SET DEFAULT 'created',
  ALTER COLUMN version_no SET DEFAULT 1;
ALTER TABLE assessment ALTER COLUMN current_version_no SET DEFAULT 1;
REVOKE INSERT ON assessment, assessment_version FROM psc_app;
REVOKE UPDATE (current_version_no) ON assessment FROM psc_app;
GRANT INSERT (id, tenant_id, product_id, environment_id, name, created_by) ON assessment TO psc_app;
GRANT INSERT (id, tenant_id, assessment_id, rules_runtime_version, pins, reason, created_by)
  ON assessment_version TO psc_app;
REVOKE UPDATE (lifecycle_state, row_version, immutable_at, closed_reason) ON assessment_version FROM psc_app;
REVOKE INSERT ON lifecycle_history FROM psc_app;
REVOKE INSERT ON scope_decision FROM psc_app;
REVOKE UPDATE (approval_state, review_id, row_version) ON scope_decision FROM psc_app;
-- Row locks (FOR SHARE, FOR UPDATE) need the right to update one column. Triggers refuse any change of the id.
GRANT UPDATE (id) ON assessment, assessment_version, scope_decision TO psc_app;
CREATE FUNCTION check_assessment_change() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
BEGIN
  IF to_jsonb(NEW) - ARRAY['name', 'current_version_no'] <> to_jsonb(OLD) - ARRAY['name', 'current_version_no']
     OR NEW.current_version_no NOT IN (OLD.current_version_no, OLD.current_version_no + 1) THEN
    RAISE EXCEPTION 'psc:assessment_identity_immutable';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER assessment_change BEFORE UPDATE ON assessment
  FOR EACH ROW EXECUTE FUNCTION check_assessment_change();

-- Cancelled versions and those that are not the current one are closed. The program always closed them; should one not be,
-- it is closed now, because all protection of the past rests on it.
ALTER TABLE assessment_version NO FORCE ROW LEVEL SECURITY;
UPDATE assessment_version v SET immutable_at = now(),
    closed_reason = CASE v.lifecycle_state WHEN 'cancelled' THEN 'cancelled' ELSE 'superseded' END
  WHERE v.immutable_at IS NULL AND (v.lifecycle_state = 'cancelled' OR EXISTS (SELECT 1 FROM assessment a
    WHERE a.tenant_id = v.tenant_id AND a.id = v.assessment_id AND a.current_version_no <> v.version_no));
ALTER TABLE assessment_version FORCE ROW LEVEL SECURITY;
ALTER TABLE assessment_version ADD CONSTRAINT assessment_version_cancelled_closed
  CHECK (lifecycle_state <> 'cancelled' OR closed_reason IS NOT NULL);

-- A closed version takes no further step, except that the current one goes from approved to monitoring, once.
CREATE FUNCTION may_go_to_monitoring(p_tenant uuid, p_version uuid) RETURNS boolean LANGUAGE sql STABLE
SET search_path = psc, pg_temp AS $$
  SELECT EXISTS (SELECT 1 FROM assessment_version v JOIN assessment a ON a.tenant_id = v.tenant_id
      AND a.id = v.assessment_id AND a.current_version_no = v.version_no
    WHERE v.tenant_id = p_tenant AND v.id = p_version AND v.closed_reason = 'completed'
      AND v.lifecycle_state = 'approved_readiness')
$$;
CREATE FUNCTION check_step_of_closed_version() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_TABLE_NAME = 'assessment_version' THEN
    IF OLD.immutable_at IS NOT NULL AND NOT may_go_to_monitoring(OLD.tenant_id, OLD.id) THEN
      RAISE EXCEPTION 'psc:version_immutable';
    END IF;
  ELSIF EXISTS (SELECT 1 FROM assessment_version v WHERE v.tenant_id = NEW.tenant_id AND v.id = NEW.version_id
        AND v.immutable_at IS NOT NULL)
      AND (NEW.from_state <> 'approved_readiness' OR NEW.to_state <> 'monitoring'
        OR NOT may_go_to_monitoring(NEW.tenant_id, NEW.version_id)
        OR EXISTS (SELECT 1 FROM lifecycle_history h WHERE h.tenant_id = NEW.tenant_id
          AND h.version_id = NEW.version_id AND h.to_state = 'monitoring')) THEN
    RAISE EXCEPTION 'psc:version_immutable';
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER assessment_version_closed BEFORE UPDATE ON assessment_version
  FOR EACH ROW EXECUTE FUNCTION check_step_of_closed_version();
CREATE TRIGGER lifecycle_history_insert BEFORE INSERT ON lifecycle_history
  FOR EACH ROW EXECUTE FUNCTION check_step_of_closed_version();
-- That one step changes the state and the history together, looked at when the transaction ends.
CREATE FUNCTION check_monitoring_is_whole() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE v_version uuid := CASE TG_TABLE_NAME WHEN 'assessment_version' THEN to_jsonb(NEW) ->> 'id'
  ELSE to_jsonb(NEW) ->> 'version_id' END;
BEGIN
  IF NOT EXISTS (SELECT 1 FROM assessment_version v JOIN lifecycle_history h ON h.tenant_id = v.tenant_id
      AND h.version_id = v.id AND h.to_state = v.lifecycle_state AND h.txid = pg_current_xact_id()
    WHERE v.tenant_id = NEW.tenant_id AND v.id = v_version AND v.lifecycle_state = 'monitoring') THEN
    RAISE EXCEPTION 'psc:version_immutable';
  END IF;
  RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER assessment_version_monitoring AFTER UPDATE ON assessment_version
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.lifecycle_state = 'monitoring')
  EXECUTE FUNCTION check_monitoring_is_whole();
CREATE CONSTRAINT TRIGGER lifecycle_history_monitoring AFTER INSERT ON lifecycle_history
  DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.to_state = 'monitoring')
  EXECUTE FUNCTION check_monitoring_is_whole();

-- The functions below trust decided reviews. So a review starts undecided, and a person asks and decides in their own
-- name: with the CHECK that both differ, two people took part. The database sets the times. It also counts how often the
-- version had come to the confirmation of its profile when that was asked for; no one else can write this number.
ALTER TABLE review_task ADD COLUMN profile_round integer;
-- The transaction that decided it. An approval and what it allows are one act; a time cannot show that.
ALTER TABLE review_task ADD COLUMN decided_txid xid8;
ALTER TABLE scope_decision ADD COLUMN approved_txid xid8;
-- A person had decided on this one before it was asked about again below: the AI does not replace it.
ALTER TABLE scope_decision ADD COLUMN person_decided boolean NOT NULL DEFAULT false;
CREATE FUNCTION profile_round(p_tenant uuid, p_version uuid) RETURNS integer LANGUAGE sql STABLE
SET search_path = psc, pg_temp AS $$
  SELECT count(*)::integer FROM lifecycle_history h
    WHERE h.tenant_id = p_tenant AND h.version_id = p_version AND h.to_state = 'profile_confirmation'
$$;
-- Questions and answers from before do not say which round they belong to, and nothing is guessed: they get no number and
-- do not count. Every version that waits at this step is asked anew, in the name of whoever took the step last.
CREATE FUNCTION audit_upgrade(p_tenant uuid, p_action text, p_type text, p_subject uuid, p_details jsonb) RETURNS void
LANGUAGE sql SET search_path = psc, pg_temp AS $$
  INSERT INTO audit_event (tenant_id, actor_user_id, action, outcome, subject_type, subject_id, details)
    VALUES (p_tenant, NULL, p_action, 'success', p_type, p_subject::text, p_details || '{"raisedBy": "upgrade_V45"}')
$$;
-- A question the upgrade asks is audited and announced like any other.
CREATE FUNCTION announce_upgrade_review() RETURNS trigger LANGUAGE plpgsql SET search_path = psc, pg_temp AS $$
DECLARE v_event uuid := gen_random_uuid();
BEGIN
  PERFORM audit_upgrade(NEW.tenant_id, 'raiseReviewTask', 'review_task', NEW.id, jsonb_build_object('kind', NEW.kind,
    'subjectType', NEW.subject_type, 'subjectRef', NEW.subject_ref, 'versionId', NEW.version_id::text));
  INSERT INTO outbox_event (id, tenant_id, event_type, subject_kind, subject_id, envelope)
    VALUES (v_event, NEW.tenant_id, 'review.created', 'review_task', NEW.id::text,
      jsonb_build_object('schemaVersion', '1.0', 'eventId', v_event::text, 'eventType', 'review.created',
        'tenantId', NEW.tenant_id::text,
        'occurredAt', to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
        'source', 'psc-core', 'subject', jsonb_build_object('kind', 'review_task', 'id', NEW.id::text),
        'relatedIds', jsonb_build_array(NEW.assessment_id::text, NEW.version_id::text),
        'correlationId', 'none', 'idempotencyKey', v_event::text, 'orderingKey', NEW.tenant_id::text));
  RETURN NULL;
END $$;
CREATE TRIGGER announce_upgrade_review AFTER INSERT ON review_task
  FOR EACH ROW EXECUTE FUNCTION announce_upgrade_review();
WITH gone AS (
  UPDATE review_task r SET status = 'cancelled', row_version = r.row_version + 1
    FROM assessment_version v WHERE v.tenant_id = r.tenant_id AND v.id = r.version_id AND v.immutable_at IS NULL
      AND r.kind = 'profile_confirmation' AND r.status IN ('open', 'assigned')
    RETURNING r.tenant_id, r.id, r.version_id)
SELECT audit_upgrade(tenant_id, 'cancelReviewTask', 'review_task', id,
  jsonb_build_object('kind', 'profile_confirmation', 'versionId', version_id::text)) FROM gone;
ALTER TABLE lifecycle_history NO FORCE ROW LEVEL SECURITY;
INSERT INTO review_task (id, tenant_id, version_id, assessment_id, product_id, kind, subject_type, subject_ref,
    requested_by, payload, status, due_at, expires_at, profile_round)
  SELECT gen_random_uuid(), v.tenant_id, v.id, v.assessment_id, a.product_id, 'profile_confirmation',
      'assessment_version', v.id::text, coalesce((SELECT h.actor_id FROM lifecycle_history h
        WHERE h.tenant_id = v.tenant_id AND h.version_id = v.id AND h.to_state = 'profile_confirmation'
        ORDER BY h.created_at DESC, h.txid DESC LIMIT 1), v.created_by),
      '{}', 'open', now() + interval '14 days', now() + interval '14 days', profile_round(v.tenant_id, v.id)
    FROM assessment_version v JOIN assessment a ON a.tenant_id = v.tenant_id AND a.id = v.assessment_id
    WHERE v.lifecycle_state = 'profile_confirmation' AND v.immutable_at IS NULL;
ALTER TABLE lifecycle_history FORCE ROW LEVEL SECURITY;

-- The same for approved exclusions in versions that go on: nothing in an old record proves that a second person approved
-- just this. The old decision and its review stay as they are, replaced by the same proposal, which waits for approval.
ALTER TABLE scope_decision NO FORCE ROW LEVEL SECURITY;
ALTER TABLE scope_decision DISABLE TRIGGER scope_decision_change;
DO $$
DECLARE
  v_old scope_decision%ROWTYPE;
  v_id uuid;
  v_review uuid;
BEGIN
  FOR v_old IN SELECT s.* FROM scope_decision s JOIN assessment_version v ON v.tenant_id = s.tenant_id
        AND v.id = s.version_id AND v.immutable_at IS NULL WHERE s.approval_state = 'accepted' LOOP
    v_id := gen_random_uuid();
    v_review := gen_random_uuid();
    UPDATE scope_decision SET approval_state = 'superseded', row_version = row_version + 1
      WHERE tenant_id = v_old.tenant_id AND id = v_old.id;
    WITH gone AS (
      UPDATE review_task SET status = 'cancelled', row_version = row_version + 1
        WHERE tenant_id = v_old.tenant_id AND version_id = v_old.version_id AND kind = 'scope_approval'
          AND subject_ref = v_old.id::text AND status IN ('open', 'assigned') RETURNING id)
    INSERT INTO audit_event (tenant_id, action, outcome, subject_type, subject_id, details)
      SELECT v_old.tenant_id, 'cancelReviewTask', 'success', 'review_task', id::text, jsonb_build_object(
        'kind', 'scope_approval', 'subjectRef', v_old.id::text, 'raisedBy', 'upgrade_V45') FROM gone;
    PERFORM audit_upgrade(v_old.tenant_id, 'supersedeScopeDecision', 'scope_decision', v_old.id, jsonb_build_object(
      'componentRef', v_old.component_ref, 'previousState', 'accepted', 'replacedBy', v_id::text,
      'reviewId', v_review::text, 'versionId', v_old.version_id::text));
    INSERT INTO review_task (id, tenant_id, version_id, assessment_id, product_id, kind, subject_type, subject_ref,
        requested_by, payload, status, due_at, expires_at)
      SELECT v_review, v.tenant_id, v.id, v.assessment_id, a.product_id, 'scope_approval', 'scope_decision', v_id::text,
          v_old.proposed_by, jsonb_build_object('componentRef', v_old.component_ref), 'open',
          now() + interval '14 days', now() + interval '14 days'
        FROM assessment_version v JOIN assessment a ON a.tenant_id = v.tenant_id AND a.id = v.assessment_id
        WHERE v.tenant_id = v_old.tenant_id AND v.id = v_old.version_id;
    INSERT INTO scope_decision SELECT (jsonb_populate_record(v_old, jsonb_build_object('id', v_id, 'review_id', v_review,
      'approval_state', 'pending', 'created_at', now(), 'row_version', 1, 'person_decided', true))).*;
  END LOOP;
END $$;
ALTER TABLE scope_decision ENABLE TRIGGER scope_decision_change;
DROP TRIGGER announce_upgrade_review ON review_task;
DROP FUNCTION announce_upgrade_review();
DROP FUNCTION audit_upgrade(uuid, text, text, uuid, jsonb);
ALTER TABLE scope_decision FORCE ROW LEVEL SECURITY;

-- A review is about one version, its assessment and its product: who may decide it follows from the last two.
CREATE FUNCTION review_fits(p_tenant uuid, p_version uuid, p_assessment uuid, p_product uuid) RETURNS boolean
LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT EXISTS (SELECT 1 FROM assessment_version v JOIN assessment a ON a.tenant_id = v.tenant_id
      AND a.id = v.assessment_id
    WHERE v.tenant_id = p_tenant AND v.id = p_version AND a.id = p_assessment AND a.product_id = p_product)
$$;
-- Whether a review is the one question about a scope decision. Every decision has its own, so if somebody asked about it
-- twice, whatever became of that, neither counts.
CREATE FUNCTION scope_review_fits(p_tenant uuid, p_version uuid, p_decision uuid, p_review uuid) RETURNS boolean
LANGUAGE sql STABLE SET search_path = psc, pg_temp AS $$
  SELECT count(*) = 1 AND coalesce(bool_and(r.id = p_review AND r.version_id = p_version
      AND r.subject_type = 'scope_decision' AND review_fits(p_tenant, p_version, r.assessment_id, r.product_id)), false)
    FROM review_task r
    WHERE r.tenant_id = p_tenant AND r.kind = 'scope_approval' AND r.subject_ref = p_decision::text
$$;
-- A reason that shows something: not only blanks, control, format and filler characters. The program knows more of them,
-- such as accents without a letter; a test compares both.
CREATE FUNCTION reason_visible(p_reason text) RETURNS boolean LANGUAGE sql IMMUTABLE SET search_path = psc, pg_temp AS $$
  SELECT coalesce(p_reason ~ ('[^\u0001-\u0020\u007f-\u00a0\u00ad\u0600-\u0605\u061c\u06dd\u070f\u0890\u0891\u08e2'
    || '\u115f\u1160\u1680\u180e\u2000-\u200f\u2028-\u202f\u205f-\u206f\u2800\u3000\u3164\ufeff\uffa0\ufff0-\ufffb'
    || '\U000110bd\U000110cd\U00013430-\U0001343f\U0001bca0-\U0001bca3\U0001d173-\U0001d17a\U000e0000-\U000e0fff]'),
    false)
$$;
-- What a second person said about the profile in the present round. The program asks once per round; if there is a second
-- question, whatever became of it, there is no answer. The program asks this function, too.
CREATE FUNCTION profile_answer(p_tenant uuid, p_version uuid) RETURNS text LANGUAGE sql STABLE
SET search_path = psc, pg_temp AS $$
  SELECT CASE WHEN count(*) = 1 THEN min(r.decision) FILTER (WHERE r.status = 'decided'
      AND r.decided_by <> r.requested_by AND r.subject_type = 'assessment_version' AND r.subject_ref = p_version::text
      AND review_fits(p_tenant, p_version, r.assessment_id, r.product_id)) END
    FROM review_task r WHERE r.tenant_id = p_tenant AND r.version_id = p_version AND r.kind = 'profile_confirmation'
      AND r.profile_round = profile_round(p_tenant, p_version)
$$;

CREATE FUNCTION check_review_task_decision() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
DECLARE v_user uuid := nullif(current_setting('app.user_id', true), '')::uuid;
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF NEW.status <> 'open' OR num_nonnulls(NEW.decision, NEW.decided_by, NEW.decided_at) > 0 THEN
      RAISE EXCEPTION 'psc:review_starts_open';
    END IF;
    IF NEW.kind IN ('profile_confirmation', 'scope_approval', 'migration_approval')
       AND (NEW.requested_by IS NULL OR NEW.requested_by IS DISTINCT FROM v_user) THEN
      RAISE EXCEPTION 'psc:actor_mismatch';
    END IF;
    IF NOT review_fits(NEW.tenant_id, NEW.version_id, NEW.assessment_id, NEW.product_id)
       OR NEW.subject_type <> (CASE WHEN NEW.kind = 'scope_approval' THEN 'scope_decision'
         WHEN NEW.kind IN ('profile_confirmation', 'migration_approval') THEN 'assessment_version'
         ELSE NEW.subject_type END) THEN
      RAISE EXCEPTION 'psc:review_mismatch';
    END IF;
    NEW.created_at := now();
    NEW.profile_round := CASE NEW.kind WHEN 'profile_confirmation' THEN profile_round(NEW.tenant_id, NEW.version_id) END;
  ELSIF OLD.status = 'expired' AND NEW.status <> 'cancelled' THEN
    RAISE EXCEPTION 'psc:review_closed';
  ELSIF NEW.status = 'decided' AND OLD.status <> 'decided' THEN
    IF NEW.decided_by IS DISTINCT FROM v_user THEN
      RAISE EXCEPTION 'psc:actor_mismatch';
    END IF;
    IF NEW.decided_by <> OLD.assignee_id THEN
      RAISE EXCEPTION 'psc:review_assigned_to_other';
    END IF;
    -- Whose time has run out takes the task again first, if nobody else has.
    IF OLD.status = 'assigned' AND OLD.expires_at <= clock_timestamp() THEN
      RAISE EXCEPTION 'psc:review_assignment_expired';
    END IF;
    NEW.decided_at := now();
    NEW.decided_txid := pg_current_xact_id();
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER review_task_decision BEFORE INSERT OR UPDATE ON review_task
  FOR EACH ROW EXECUTE FUNCTION check_review_task_decision();

-- What a person said about a requirement, such as "missing", is recorded in their own name as well.
CREATE FUNCTION check_status_proposal_author() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.source IN ('human', 'review')
     AND NEW.author_id IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  NEW.created_at := now();
  RETURN NEW;
END $$;
CREATE TRIGGER status_proposal_author BEFORE INSERT ON status_proposal
  FOR EACH ROW EXECUTE FUNCTION check_status_proposal_author();

-- The edges of the state machine; a test compares them with the program's.
CREATE FUNCTION lifecycle_edge(p_from text, p_to text) RETURNS boolean LANGUAGE sql IMMUTABLE
SET search_path = psc, pg_temp AS $$
  SELECT coalesce(CASE
    WHEN p_to = 'cancelled' THEN p_from NOT IN ('approved_readiness', 'monitoring', 'cancelled')
    ELSE (p_from, p_to) IN (
      ('created', 'discovery'), ('discovery', 'profile_confirmation'), ('profile_confirmation', 'scoping'),
      ('profile_confirmation', 'discovery'), ('scoping', 'scope_review'), ('scope_review', 'applicability'),
      ('scope_review', 'scoping'), ('scope_review', 'discovery'), ('applicability', 'planning'),
      ('planning', 'collection'), ('collection', 'testing_authorization'), ('collection', 'validation'),
      ('testing_authorization', 'pending_test_results'), ('pending_test_results', 'validation'),
      ('validation', 'verification'), ('validation', 'scoping'), ('verification', 'gap_analysis'),
      ('gap_analysis', 'reporting'), ('gap_analysis', 'remediation'), ('remediation', 'validation'),
      ('remediation', 'reporting'), ('reporting', 'final_review'), ('final_review', 'collection'),
      ('final_review', 'approved_readiness'), ('approved_readiness', 'monitoring')) END, false)
$$;

-- What the program has to have checked for an edge: exactly these, no more and no fewer.
CREATE FUNCTION lifecycle_conditions(p_from text, p_to text) RETURNS text[] LANGUAGE sql IMMUTABLE
SET search_path = psc, pg_temp AS $$
  SELECT CASE WHEN p_to = 'cancelled' THEN ARRAY['cancellation'] ELSE CASE p_from || '->' || p_to
    WHEN 'profile_confirmation->scoping' THEN ARRAY['profile_confirmed']
    WHEN 'profile_confirmation->discovery' THEN ARRAY['profile_rejected']
    WHEN 'scoping->scope_review' THEN ARRAY['scope_decisions_proposed']
    WHEN 'scope_review->applicability' THEN ARRAY['scope_approved', 'exclusions_supported']
    WHEN 'applicability->planning' THEN ARRAY['applicability_resolved', 'not_applicable_supported']
    WHEN 'planning->collection' THEN ARRAY['evidence_plan_complete', 'plans_saved']
    WHEN 'collection->testing_authorization' THEN ARRAY['tests_planned']
    WHEN 'collection->validation' THEN
      ARRAY['collection_attempted', 'tests_authorized_or_blocked', 'test_jobs_terminal']
    WHEN 'testing_authorization->pending_test_results' THEN ARRAY['tests_authorized_or_blocked']
    WHEN 'pending_test_results->validation' THEN
      ARRAY['collection_attempted', 'tests_authorized_or_blocked', 'test_jobs_terminal']
    WHEN 'remediation->validation' THEN ARRAY['collection_attempted']
    WHEN 'verification->gap_analysis' THEN ARRAY['verifications_recorded']
    WHEN 'reporting->final_review' THEN ARRAY['draft_report']
    WHEN 'final_review->approved_readiness' THEN
      ARRAY['G12', 'exclusions_supported', 'not_applicable_supported', 'evidence_plan_complete']
    ELSE ARRAY['edge_allowed'] END END
$$;

-- Names that differ in capitals only are one component. The same rule as the program's (String.CASE_INSENSITIVE_ORDER),
-- character by character; a test compares both.
CREATE FUNCTION component_key(p_name text) RETURNS text LANGUAGE sql IMMUTABLE SET search_path = psc, pg_temp AS $$
  SELECT lower(upper(p_name COLLATE "pg_c_utf8") COLLATE "pg_c_utf8") COLLATE "C"
$$;

-- Whether a second person approved exactly this exclusion, since V45.
CREATE FUNCTION scope_approval_stands(p_tenant uuid, p_decision uuid) RETURNS boolean LANGUAGE sql STABLE
SET search_path = psc, pg_temp AS $$
  SELECT EXISTS (SELECT 1 FROM scope_decision s JOIN review_task r ON r.tenant_id = s.tenant_id AND r.id = s.review_id
    WHERE s.tenant_id = p_tenant AND s.id = p_decision AND s.approval_state = 'accepted'
      AND scope_review_fits(p_tenant, s.version_id, s.id, r.id)
      AND r.status = 'decided' AND r.decision = 'approve' AND r.decided_by <> s.proposed_by
      AND r.decided_txid = s.approved_txid)
$$;

-- Results whose evidence or confirmation is not what it was. The program asks the same functions.
-- Whether the latest conclusion was made on evidence that was withdrawn since.
CREATE FUNCTION rests_on_lost_evidence(p_tenant uuid, p_version uuid, p_requirement text) RETURNS boolean LANGUAGE sql STABLE
SET search_path = psc, pg_temp AS $$
  SELECT EXISTS (SELECT 1 FROM (SELECT q.evidence_versions, q.created_at FROM status_proposal q
      WHERE q.tenant_id = p_tenant AND q.version_id = p_version AND q.requirement_id = p_requirement
        AND q.dimension = 'finding' ORDER BY q.created_at DESC, q.id LIMIT 1) p, unnest(p.evidence_versions) AS u (id)
    WHERE NOT EXISTS (SELECT 1 FROM evidence_mapping m WHERE m.tenant_id = p_tenant AND m.version_id = p_version
        AND m.requirement_id = p_requirement AND m.evidence_version_id = u.id)
      -- It may still belong to the requirement through another accepted offer.
      OR EXISTS (SELECT 1 FROM evidence_share h WHERE h.tenant_id = p_tenant AND h.version_id = p_version
        AND h.evidence_version_id = u.id AND p_requirement = ANY (h.requirement_ids) AND h.status = 'withdrawn'
        AND h.decided_by IS NOT NULL AND h.withdrawn_at > p.created_at AND NOT h.after_closure))
$$;
-- Concluded requirements whose conclusion was made on evidence that was replaced or withdrawn since.
CREATE FUNCTION concluded_on_replaced_evidence(p_tenant uuid, p_version uuid) RETURNS text[] LANGUAGE sql STABLE
SET search_path = psc, pg_temp AS $$
  SELECT ARRAY(SELECT s.requirement_id FROM requirement_status s JOIN LATERAL (SELECT q.evidence_versions
      FROM status_proposal q WHERE q.tenant_id = s.tenant_id AND q.version_id = s.version_id
        AND q.requirement_id = s.requirement_id AND q.dimension = 'finding' ORDER BY q.created_at DESC, q.id LIMIT 1) p ON true
    WHERE s.tenant_id = p_tenant AND s.version_id = p_version AND s.finding IN ('satisfied', 'not_satisfied')
      AND (EXISTS (SELECT 1 FROM evidence_mapping m
          JOIN evidence_version e ON e.tenant_id = m.tenant_id AND e.id = m.evidence_version_id
          JOIN evidence_record r ON r.tenant_id = e.tenant_id AND r.id = e.evidence_id AND r.current_version_no > e.version_no
          WHERE m.tenant_id = s.tenant_id AND m.version_id = s.version_id AND m.requirement_id = s.requirement_id
            AND (p.evidence_versions IS NULL OR e.id = ANY (p.evidence_versions)))
        OR rests_on_lost_evidence(s.tenant_id, s.version_id, s.requirement_id))
    ORDER BY s.ordinal, s.requirement_id)
$$;
-- Satisfied critical requirements whose confirmation by a second person was about other evidence or answers.
CREATE FUNCTION confirmations_outdated(p_tenant uuid, p_version uuid) RETURNS text[] LANGUAGE sql STABLE
SET search_path = psc, pg_temp AS $$
  SELECT ARRAY(SELECT s.requirement_id FROM requirement_status s JOIN verification_record c ON c.tenant_id = s.tenant_id
      AND c.id = s.verification_id
    WHERE s.tenant_id = p_tenant AND s.version_id = p_version AND s.critical AND s.finding = 'satisfied'
      AND NOT EXISTS (SELECT 1 FROM evidence_basis(c.tenant_id, c.version_id, c.requirement_id) b
        WHERE b.evidence_versions = c.evidence_versions AND b.readings = c.readings)
    ORDER BY s.ordinal, s.requirement_id)
$$;

-- Whether a condition holds, from the stored rows and not from what the program says. NULL for the conditions, or parts
-- of them, that only the program can check, because they need the rules engine or the whole text of the pack: that
-- exclusions and "not applicable" follow from the facts; that an entry of the plan says what the pack says; that the report is
-- of the present results; that evidence behind a result is still sufficient; that a reason is more than accents.
CREATE FUNCTION lifecycle_condition_holds(p_tenant uuid, p_version uuid, p_condition text) RETURNS boolean
LANGUAGE plpgsql STABLE SET search_path = psc, pg_temp AS $$
DECLARE
  v_open text[] := ARRAY(SELECT r.kind FROM review_task r
    WHERE r.tenant_id = p_tenant AND r.version_id = p_version AND r.status IN ('open', 'assigned'));
BEGIN
  CASE
    WHEN p_condition IN ('profile_confirmed', 'profile_rejected') THEN
      RETURN coalesce(NOT 'profile_confirmation' = ANY (v_open) AND profile_answer(p_tenant, p_version)
        = CASE p_condition WHEN 'profile_confirmed' THEN 'approve' ELSE 'reject' END, false);
    WHEN p_condition = 'scope_decisions_proposed' THEN
      RETURN EXISTS (SELECT 1 FROM scope_decision s WHERE s.tenant_id = p_tenant AND s.version_id = p_version
        AND s.approval_state <> 'superseded');
    WHEN p_condition = 'scope_approved' THEN
      RETURN coalesce((SELECT bool_and(s.approval_state = CASE s.decision WHEN 'out' THEN 'accepted'
          ELSE 'not_required' END) FROM scope_decision s
        WHERE s.tenant_id = p_tenant AND s.version_id = p_version AND s.approval_state <> 'superseded'), false);
    WHEN p_condition = 'exclusions_supported' THEN
      RETURN CASE WHEN EXISTS (SELECT 1 FROM scope_decision s WHERE s.tenant_id = p_tenant AND s.version_id = p_version
        AND s.approval_state <> 'superseded' AND s.decision = 'out' AND NOT scope_approval_stands(p_tenant, s.id))
        -- Names that differ in capitals only are one component, with one decision.
        OR EXISTS (SELECT 1 FROM scope_decision s WHERE s.tenant_id = p_tenant AND s.version_id = p_version
          AND s.approval_state <> 'superseded' GROUP BY component_key(s.component_ref) HAVING count(*) > 1) THEN false END;
    WHEN p_condition = 'applicability_resolved' THEN
      RETURN coalesce((SELECT bool_and(s.applicability <> 'undetermined') FROM requirement_status s
        WHERE s.tenant_id = p_tenant AND s.version_id = p_version), false);
    WHEN p_condition = 'evidence_plan_complete' THEN
      -- For an assessment from before V44 the program makes the plan before it asks.
      RETURN EXISTS (SELECT 1 FROM evidence_plan e WHERE e.tenant_id = p_tenant AND e.version_id = p_version)
        -- From the catalogue: a requirement that has lost its status is missing, too.
        AND NOT EXISTS (SELECT 1 FROM assessment_pack a JOIN requirement q ON q.pack_version_id = a.pack_version_id
          WHERE a.tenant_id = p_tenant AND a.version_id = p_version AND q.assessable
            AND NOT EXISTS (SELECT 1 FROM requirement_status s WHERE s.tenant_id = p_tenant
              AND s.version_id = p_version AND s.requirement_id = q.requirement_id))
        AND NOT EXISTS (SELECT 1 FROM requirement_status s
          LEFT JOIN testing_procedure p
            ON p.pack_version_id = s.pack_version_id AND p.requirement_id = s.requirement_id
          WHERE s.tenant_id = p_tenant AND s.version_id = p_version AND s.applicability <> 'not_applicable'
            AND NOT EXISTS (SELECT 1 FROM evidence_plan_entry e WHERE e.tenant_id = p_tenant
              AND e.version_id = p_version AND e.requirement_id = s.requirement_id AND e.state = 'planned'
              AND (p.procedure_id IS NULL OR e.procedure_id = p.procedure_id)));
    WHEN p_condition IN ('plans_saved', 'collection_attempted') THEN
      RETURN (p_condition = 'plans_saved' AND EXISTS (SELECT 1 FROM requirement_status s
          WHERE s.tenant_id = p_tenant AND s.version_id = p_version AND s.applicability <> 'not_applicable'
            AND s.evidence_collection <> 'not_requested'))
        OR NOT EXISTS (SELECT 1 FROM requirement_status s
          WHERE s.tenant_id = p_tenant AND s.version_id = p_version AND s.applicability <> 'not_applicable'
            AND s.evidence_collection = 'not_requested'
            -- Unless a person said last, with a reason, that it is missing.
            AND NOT (s.evidence_validation = 'missing' AND coalesce((SELECT x.source = 'human'
                AND x.proposed_value = 'missing' AND reason_visible(x.rationale) FROM status_proposal x
              WHERE x.tenant_id = p_tenant AND x.version_id = p_version AND x.requirement_id = s.requirement_id
                AND x.dimension = 'evidence_validation' ORDER BY x.created_at DESC, x.id LIMIT 1), false)));
    WHEN p_condition = 'tests_planned' THEN
      RETURN EXISTS (SELECT 1 FROM requirement_status s WHERE s.tenant_id = p_tenant AND s.version_id = p_version
        AND s.testing NOT IN ('not_required', 'blocked'));
    WHEN p_condition = 'tests_authorized_or_blocked' THEN
      RETURN NOT EXISTS (SELECT 1 FROM requirement_status s WHERE s.tenant_id = p_tenant AND s.version_id = p_version
        AND s.testing IN ('planned', 'awaiting_authorization'));
    WHEN p_condition = 'test_jobs_terminal' THEN
      RETURN NOT EXISTS (SELECT 1 FROM requirement_status s WHERE s.tenant_id = p_tenant AND s.version_id = p_version
        AND s.testing IN ('authorized', 'running', 'pending_results'));
    WHEN p_condition = 'verifications_recorded' THEN
      RETURN NOT 'verification_escalation' = ANY (v_open);
    WHEN p_condition = 'draft_report' THEN
      RETURN EXISTS (SELECT 1 FROM report r WHERE r.tenant_id = p_tenant AND r.version_id = p_version
        AND r.report_type = 'compliance_gap_assessment');
    WHEN p_condition = 'G12' THEN
      RETURN cardinality(v_open) = 0
        AND coalesce((SELECT bool_and(s.applicability IN ('applicable', 'not_applicable')
            AND s.finding NOT IN ('not_assessed', 'assessment_in_progress')
            AND NOT (s.finding = 'satisfied' AND s.testing IN ('blocked', 'planned', 'awaiting_authorization',
              'authorized', 'running', 'pending_results', 'cancelled'))) FROM requirement_status s
          WHERE s.tenant_id = p_tenant AND s.version_id = p_version), false)
        AND cardinality(concluded_on_replaced_evidence(p_tenant, p_version)) = 0
        AND cardinality(confirmations_outdated(p_tenant, p_version)) = 0
        AND NOT EXISTS (SELECT 1 FROM assessment_pack a JOIN pack_version p ON p.id = a.pack_version_id
          WHERE a.tenant_id = p_tenant AND a.version_id = p_version AND p.state IN ('advisory', 'withdrawn'));
    ELSE
      RETURN NULL;
  END CASE;
END $$;

-- One step of the lifecycle with the conditions that were checked. Returns the new row version.
CREATE FUNCTION apply_lifecycle_transition(
    p_version uuid, p_expected_row_version bigint, p_to text, p_actor uuid, p_rationale text, p_conditions jsonb)
    RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
  v_row assessment_version%ROWTYPE;
  v_closed text := CASE p_to WHEN 'approved_readiness' THEN 'completed' WHEN 'cancelled' THEN 'cancelled' END;
  v_needed text[];
  v_condition text;
BEGIN
  IF p_actor IS NULL OR p_actor IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  SELECT * INTO v_row FROM assessment_version WHERE tenant_id = v_tenant AND id = p_version FOR UPDATE;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:not_found';
  END IF;
  IF v_row.row_version IS DISTINCT FROM p_expected_row_version THEN
    RAISE EXCEPTION 'psc:stale_row_version';
  END IF;
  -- A closed version stays as it is; only the current one may still go from approved to monitoring.
  IF v_row.immutable_at IS NOT NULL AND (v_row.closed_reason <> 'completed' OR NOT EXISTS (SELECT 1 FROM assessment a
      WHERE a.tenant_id = v_tenant AND a.id = v_row.assessment_id AND a.current_version_no = v_row.version_no)) THEN
    RAISE EXCEPTION 'psc:version_immutable';
  END IF;
  IF NOT lifecycle_edge(v_row.lifecycle_state, p_to) THEN
    RAISE EXCEPTION 'psc:lifecycle_edge';
  END IF;
  -- Exactly the conditions of this edge, each once and met.
  v_needed := lifecycle_conditions(v_row.lifecycle_state, p_to);
  IF jsonb_typeof(p_conditions) IS DISTINCT FROM 'array' THEN
    RAISE EXCEPTION 'psc:lifecycle_conditions';
  END IF;
  IF ARRAY(SELECT c ->> 'predicate' FROM jsonb_array_elements(p_conditions) c ORDER BY 1)
       IS DISTINCT FROM ARRAY(SELECT n FROM unnest(v_needed) n ORDER BY 1)
     OR EXISTS (SELECT 1 FROM jsonb_array_elements(p_conditions) c WHERE c ->> 'result' IS DISTINCT FROM 'met') THEN
    RAISE EXCEPTION 'psc:lifecycle_conditions';
  END IF;
  -- And each one true, whatever the program says.
  FOREACH v_condition IN ARRAY v_needed LOOP
    IF NOT coalesce(lifecycle_condition_holds(v_tenant, p_version, v_condition), true) THEN
      RAISE EXCEPTION 'psc:lifecycle_condition_false' USING DETAIL = v_condition;
    END IF;
  END LOOP;
  INSERT INTO lifecycle_history (id, tenant_id, version_id, from_state, to_state, actor_id, rationale, predicates)
    VALUES (gen_random_uuid(), v_tenant, p_version, v_row.lifecycle_state, p_to, p_actor, p_rationale, p_conditions);
  UPDATE assessment_version SET lifecycle_state = p_to, row_version = row_version + 1,
      immutable_at = CASE WHEN v_closed IS NULL THEN immutable_at ELSE now() END,
      closed_reason = coalesce(v_closed, closed_reason)
    WHERE tenant_id = v_tenant AND id = p_version;
  RETURN v_row.row_version + 1;
END $$;

-- The next version of an assessment, from the one request that a second person approved: closes the version the request
-- names, if it is still open, and makes the new one the current one. A request counts once: afterwards its version is
-- no longer the current one. Returns the number of the new version.
CREATE FUNCTION create_next_assessment_version(
    p_review uuid, p_id uuid, p_runtime text, p_pins jsonb, p_reason text) RETURNS integer
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
  v_actor uuid := nullif(current_setting('app.user_id', true), '')::uuid;
  v_review review_task%ROWTYPE;
  v_old assessment_version%ROWTYPE;
  v_target uuid;
BEGIN
  SELECT * INTO v_review FROM review_task WHERE tenant_id = v_tenant AND id = p_review FOR SHARE;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:not_found';
  END IF;
  IF v_actor IS NULL OR v_review.kind <> 'migration_approval' OR v_review.status <> 'decided'
     OR v_review.decision IS DISTINCT FROM 'approve' OR v_review.decided_by IS DISTINCT FROM v_actor
     -- The approval and the version are one act, so none waits to be used later.
     OR v_review.decided_txid IS DISTINCT FROM pg_current_xact_id()
     OR NOT review_fits(v_tenant, v_review.version_id, v_review.assessment_id, v_review.product_id)
     OR v_review.requested_by IS NULL OR v_review.requested_by = v_actor
     OR v_review.subject_type <> 'assessment_version' OR v_review.subject_ref <> v_review.version_id::text THEN
    RAISE EXCEPTION 'psc:version_without_request';
  END IF;
  -- The assessment first, as the program does: one next version at a time.
  PERFORM 1 FROM assessment WHERE tenant_id = v_tenant AND id = v_review.assessment_id FOR UPDATE;
  SELECT v.* INTO v_old FROM assessment_version v
    JOIN assessment a ON a.tenant_id = v.tenant_id AND a.id = v.assessment_id AND a.current_version_no = v.version_no
    WHERE v.tenant_id = v_tenant AND v.id = v_review.version_id AND v.assessment_id = v_review.assessment_id
    FOR UPDATE OF v;
  IF NOT FOUND THEN
    RAISE EXCEPTION 'psc:version_request_stale';
  END IF;
  -- The pack version that was approved, of the same pack.
  SELECT t.id INTO v_target FROM pack_version t
    JOIN assessment_pack a ON a.tenant_id = v_tenant AND a.version_id = v_old.id
    JOIN pack_version o ON o.id = a.pack_version_id AND o.pack_id = t.pack_id
    WHERE t.id::text = v_review.payload ->> 'targetPackVersionId' AND t.state = 'published';
  IF v_target IS NULL THEN
    RAISE EXCEPTION 'psc:pack_version_not_usable';
  END IF;
  UPDATE assessment_version SET immutable_at = now(), closed_reason = 'superseded', row_version = row_version + 1
    WHERE tenant_id = v_tenant AND id = v_old.id AND immutable_at IS NULL;
  INSERT INTO assessment_version (id, tenant_id, assessment_id, version_no, supersedes_version_no,
      rules_runtime_version, pins, reason, created_by)
    VALUES (p_id, v_tenant, v_old.assessment_id, v_old.version_no + 1, v_old.version_no, p_runtime, p_pins, p_reason,
      v_actor);
  INSERT INTO assessment_pack (tenant_id, version_id, pack_version_id) VALUES (v_tenant, p_id, v_target);
  UPDATE assessment SET current_version_no = v_old.version_no + 1
    WHERE tenant_id = v_tenant AND id = v_old.assessment_id;
  RETURN v_old.version_no + 1;
END $$;

-- Records a scope decision in place of the one in force. An exclusion waits for the review it names; the AI never
-- replaces what a person said or approved. Capitals make no other component (see component_key), and a decision is not replaced while its
-- review is open. Returns the decision it replaces, if there is one.
CREATE FUNCTION record_scope_decision(
    p_id uuid, p_version uuid, p_component text, p_category text, p_decision text, p_justification text,
    p_actor uuid, p_run uuid, p_citations jsonb, p_review uuid) RETURNS uuid
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
  v_state text;
  v_prior scope_decision%ROWTYPE;
  v_replaced uuid;
BEGIN
  IF p_actor IS NULL OR p_actor IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid THEN
    RAISE EXCEPTION 'psc:actor_mismatch';
  END IF;
  SELECT lifecycle_state INTO v_state FROM assessment_version
    WHERE tenant_id = v_tenant AND id = p_version FOR SHARE;
  IF v_state IS NULL THEN
    RAISE EXCEPTION 'psc:not_found';
  END IF;
  IF v_state NOT IN ('scoping', 'scope_review') THEN
    RAISE EXCEPTION 'psc:lifecycle_state';
  END IF;
  IF (p_decision = 'out') <> (p_review IS NOT NULL) OR (p_review IS NOT NULL AND NOT EXISTS (
      SELECT 1 FROM review_task r WHERE r.tenant_id = v_tenant AND r.id = p_review
        AND scope_review_fits(v_tenant, p_version, p_id, r.id) AND r.status IN ('open', 'assigned'))) THEN
    RAISE EXCEPTION 'psc:scope_review_required';
  END IF;
  -- One at a time, so that two first decisions for "Shop" and "shop" see each other. The program takes it first, too.
  PERFORM pg_advisory_xact_lock(hashtextextended('psc:scope:' || p_version, 0));
  FOR v_prior IN SELECT * FROM scope_decision WHERE tenant_id = v_tenant AND version_id = p_version
      AND component_key(component_ref) = component_key(p_component)
      AND approval_state <> 'superseded' ORDER BY id FOR UPDATE LOOP
    IF p_run IS NOT NULL AND (v_prior.source <> 'ai' OR v_prior.person_decided
        OR v_prior.approval_state IN ('accepted', 'rejected')) THEN
      RAISE EXCEPTION 'psc:scope_decision_human_owned';
    END IF;
    IF EXISTS (SELECT 1 FROM review_task r WHERE r.tenant_id = v_tenant AND r.version_id = p_version
        AND r.kind = 'scope_approval' AND r.subject_ref = v_prior.id::text AND r.status IN ('open', 'assigned')) THEN
      RAISE EXCEPTION 'psc:scope_review_open';
    END IF;
    UPDATE scope_decision SET approval_state = 'superseded', row_version = row_version + 1
      WHERE tenant_id = v_tenant AND id = v_prior.id;
    -- The one of exactly this name, if capitals once made two of them.
    IF v_replaced IS NULL OR v_prior.component_ref = p_component THEN
      v_replaced := v_prior.id;
    END IF;
  END LOOP;
  INSERT INTO scope_decision (id, tenant_id, version_id, component_ref, category, decision, justification,
      approval_state, review_id, proposed_by, source, agent_run_id, citations, category_of_pack)
    VALUES (p_id, v_tenant, p_version, p_component, p_category, p_decision, p_justification,
      CASE p_decision WHEN 'out' THEN 'pending' ELSE 'not_required' END, p_review, p_actor,
      CASE WHEN p_run IS NULL THEN 'human' ELSE 'ai' END, p_run, p_citations, true);
  RETURN v_replaced;
END $$;

-- A second person decides an exclusion; whoever proposed it cannot approve it.
CREATE FUNCTION decide_scope_decision(p_id uuid, p_review uuid, p_approve boolean) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
DECLARE
  v_tenant uuid := nullif(current_setting('app.tenant_id', true), '')::uuid;
  v_actor uuid := nullif(current_setting('app.user_id', true), '')::uuid;
  v_row scope_decision%ROWTYPE;
BEGIN
  SELECT * INTO v_row FROM scope_decision WHERE tenant_id = v_tenant AND id = p_id FOR UPDATE;
  IF NOT FOUND OR p_review IS NULL OR v_row.review_id IS DISTINCT FROM p_review THEN
    RAISE EXCEPTION 'psc:not_found';
  END IF;
  IF v_row.approval_state <> 'pending' OR p_approve IS NULL THEN
    RAISE EXCEPTION 'psc:scope_decision_decided';
  END IF;
  IF v_actor IS NULL OR (p_approve AND v_actor = v_row.proposed_by) THEN
    RAISE EXCEPTION 'psc:sod_violation';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM review_task r WHERE r.tenant_id = v_tenant AND r.id = p_review AND r.status = 'decided'
      AND scope_review_fits(v_tenant, v_row.version_id, p_id, r.id) AND r.decided_txid = pg_current_xact_id()
      AND r.decision = CASE WHEN p_approve THEN 'approve' ELSE 'reject' END AND r.decided_by = v_actor) THEN
    RAISE EXCEPTION 'psc:scope_review_required';
  END IF;
  UPDATE scope_decision SET approval_state = CASE WHEN p_approve THEN 'accepted' ELSE 'rejected' END,
      approved_txid = CASE WHEN p_approve THEN pg_current_xact_id() END,
      row_version = row_version + 1
    WHERE tenant_id = v_tenant AND id = p_id;
END $$;

REVOKE ALL ON FUNCTION lifecycle_edge(text, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION profile_answer(uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION review_fits(uuid, uuid, uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION scope_review_fits(uuid, uuid, uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION reason_visible(text) FROM PUBLIC;
REVOKE ALL ON FUNCTION component_key(text) FROM PUBLIC;
REVOKE ALL ON FUNCTION rests_on_lost_evidence(uuid, uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION concluded_on_replaced_evidence(uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION confirmations_outdated(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION rests_on_lost_evidence(uuid, uuid, text), concluded_on_replaced_evidence(uuid, uuid),
  confirmations_outdated(uuid, uuid) TO psc_app;
REVOKE ALL ON FUNCTION profile_round(uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION may_go_to_monitoring(uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION scope_approval_stands(uuid, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION apply_lifecycle_transition(uuid, bigint, text, uuid, text, jsonb) FROM PUBLIC;
REVOKE ALL ON FUNCTION lifecycle_conditions(text, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION lifecycle_condition_holds(uuid, uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION create_next_assessment_version(uuid, uuid, text, jsonb, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION record_scope_decision(uuid, uuid, text, text, text, text, uuid, uuid, jsonb, uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION decide_scope_decision(uuid, uuid, boolean) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION component_key(text), profile_answer(uuid, uuid), profile_round(uuid, uuid),
  review_fits(uuid, uuid, uuid, uuid), scope_review_fits(uuid, uuid, uuid, uuid), scope_approval_stands(uuid, uuid) TO psc_app;
GRANT EXECUTE ON FUNCTION apply_lifecycle_transition(uuid, bigint, text, uuid, text, jsonb),
  create_next_assessment_version(uuid, uuid, text, jsonb, text),
  record_scope_decision(uuid, uuid, text, text, text, text, uuid, uuid, jsonb, uuid),
  decide_scope_decision(uuid, uuid, boolean) TO psc_app;
