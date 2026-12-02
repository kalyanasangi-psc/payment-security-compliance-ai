-- Increment 1.3c, second re-review follow-ups (review/SECURITY_REVIEW_INCREMENT_1.3c.md).

-- Finding 3: the status generation that binds activation requests is maintained by the database.
-- Every change of status or approved roles increments it, whoever makes the change; callers can
-- neither set nor lower it.
CREATE FUNCTION stamp_operator_generation() RETURNS trigger LANGUAGE plpgsql
SET search_path = psc, pg_temp AS $$
BEGIN
  IF NEW.status IS DISTINCT FROM OLD.status
     OR NEW.approved_roles IS DISTINCT FROM OLD.approved_roles THEN
    NEW.status_generation := OLD.status_generation + 1;
  ELSE
    NEW.status_generation := OLD.status_generation;
  END IF;
  RETURN NEW;
END $$;
CREATE TRIGGER platform_operator_generation BEFORE UPDATE ON platform_operator
  FOR EACH ROW EXECUTE FUNCTION stamp_operator_generation();
REVOKE UPDATE (status_generation) ON platform_operator FROM psc_admin;

-- Finding 5: completion and release of an idempotency reservation look it up by its token.
CREATE INDEX admin_idempotency_reservation ON admin_idempotency (reservation);

-- Finding 7: the payload validator is used only inside the definer functions.
REVOKE ALL ON FUNCTION admin_valid_domains(jsonb) FROM PUBLIC;
