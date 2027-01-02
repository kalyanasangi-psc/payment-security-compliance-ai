-- Milestone P3, part 2: Core leads an assessment for a person (ADR-0025 amendment 9). Only adds, so the earlier
-- program runs with it: it does not look at the table, and nothing is led.
--
-- assessment_lead: whether Core takes the next steps of a version, in whose name, and what it waits for. One row per
-- version, off until somebody switches it on. Who switched it when is in the audit trail.

CREATE TABLE assessment_lead (
  tenant_id      uuid NOT NULL REFERENCES tenant (id),
  version_id     uuid NOT NULL,
  led            boolean NOT NULL,
  -- In whose name: whoever switched it on.
  user_id        uuid NOT NULL REFERENCES app_user (id),
  membership_id  uuid NOT NULL,
  since          timestamptz NOT NULL DEFAULT now(),
  -- A code of what it waits for, and the step it concerns; no text, no names.
  waiting        text CHECK (waiting ~ '^[a-z_]{1,64}$'),
  waiting_step   text CHECK (waiting_step ~ '^[a-z_]{1,64}$'),
  -- Work on it: one Core instance at a time.
  due_at         timestamptz NOT NULL DEFAULT now(),
  lease          uuid,
  lease_until    timestamptz,
  PRIMARY KEY (tenant_id, version_id),
  CHECK ((lease IS NULL) = (lease_until IS NULL)),
  FOREIGN KEY (tenant_id, version_id) REFERENCES assessment_version (tenant_id, id)
);
CREATE INDEX assessment_lead_due ON assessment_lead (due_at) WHERE led;

ALTER TABLE assessment_lead ENABLE ROW LEVEL SECURITY;
ALTER TABLE assessment_lead FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON assessment_lead
  USING (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid)
  WITH CHECK (tenant_id = nullif(current_setting('app.tenant_id', true), '')::uuid);

-- For the two functions below, which run as psc_owner.
CREATE POLICY owner_led_assessments ON assessment_lead TO psc_owner USING (true) WITH CHECK (true);

-- Nobody switches it on for somebody else.
CREATE FUNCTION check_assessment_lead() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF TG_OP = 'UPDATE' AND (NEW.tenant_id, NEW.version_id) IS DISTINCT FROM (OLD.tenant_id, OLD.version_id) THEN
    RAISE EXCEPTION 'psc:assessment_lead_invalid';
  END IF;
  IF TG_OP = 'INSERT' OR (NEW.user_id, NEW.membership_id) IS DISTINCT FROM (OLD.user_id, OLD.membership_id)
      OR (NEW.led AND NOT OLD.led) THEN
    IF NOT NEW.led OR NEW.user_id IS DISTINCT FROM nullif(current_setting('app.user_id', true), '')::uuid
        OR NOT EXISTS (SELECT 1 FROM membership m WHERE m.tenant_id = NEW.tenant_id AND m.id = NEW.membership_id
          AND m.user_id = NEW.user_id) THEN
      RAISE EXCEPTION 'psc:actor_mismatch';
    END IF;
    NEW.since := now();
  END IF;
  RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION check_assessment_lead() FROM PUBLIC;
CREATE TRIGGER assessment_lead_check BEFORE INSERT OR UPDATE ON assessment_lead
  FOR EACH ROW EXECUTE FUNCTION check_assessment_lead();
-- Not for a closed version; one that is led when it closes may still be switched off.
CREATE TRIGGER assessment_lead_closed_version BEFORE INSERT ON assessment_lead
  FOR EACH ROW EXECUTE FUNCTION reject_change_on_closed_version();
CREATE TRIGGER assessment_lead_closed_version_on BEFORE UPDATE ON assessment_lead
  FOR EACH ROW WHEN (NEW.led AND NOT OLD.led) EXECUTE FUNCTION reject_change_on_closed_version();

GRANT SELECT ON assessment_lead TO psc_app;
GRANT INSERT (tenant_id, version_id, led, user_id, membership_id) ON assessment_lead TO psc_app;
GRANT UPDATE (led, user_id, membership_id, waiting, waiting_step, due_at, lease, lease_until) ON assessment_lead
  TO psc_app;

-- The next assessment to look at, in all active companies: whoever waited longest. Only its id and a lease.
CREATE FUNCTION claim_led_assessment() RETURNS TABLE (version uuid, version_lease uuid)
LANGUAGE sql SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  UPDATE assessment_lead l SET lease = gen_random_uuid(), lease_until = now() + interval '5 minutes'
    WHERE (l.tenant_id, l.version_id) = (SELECT q.tenant_id, q.version_id FROM assessment_lead q
      JOIN tenant t ON t.id = q.tenant_id AND t.status = 'active'
      WHERE q.led AND q.due_at <= now() AND (q.lease_until IS NULL OR q.lease_until < now())
      ORDER BY q.due_at LIMIT 1 FOR UPDATE OF q SKIP LOCKED)
    RETURNING l.version_id, l.lease
$$;

-- In whose name the holder of the lease works.
CREATE FUNCTION led_assessment_person(p_version uuid, p_lease uuid)
  RETURNS TABLE (tenant uuid, person uuid, person_membership uuid)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = psc, pg_temp AS $$
  SELECT l.tenant_id, l.user_id, l.membership_id FROM assessment_lead l JOIN tenant t ON t.id = l.tenant_id
   WHERE l.version_id = p_version AND l.lease = p_lease AND l.lease_until > now() AND l.led AND t.status = 'active'
$$;

REVOKE ALL ON FUNCTION claim_led_assessment() FROM PUBLIC;
REVOKE ALL ON FUNCTION led_assessment_person(uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION claim_led_assessment() TO psc_app;
GRANT EXECUTE ON FUNCTION led_assessment_person(uuid, uuid) TO psc_app;

-- Why a run failed when that says nothing about its requirements: no money left, or no answer of the model. Core
-- then waits and tries them again instead of leaving them to a person.
ALTER TABLE agent_run ADD COLUMN stopped_by text
  CHECK (stopped_by IS NULL OR (stopped_by IN ('spending_limit', 'model_unavailable') AND status = 'failed'));
GRANT UPDATE (stopped_by) ON agent_run TO psc_app;
