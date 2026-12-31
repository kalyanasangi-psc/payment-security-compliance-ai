-- A5 (ADR-0010 amendment 21): the own web check is now 1.1.0. The signed order for a test names the version of this
-- row, and the test service refuses a result of any other version. One row of the catalogue changes; tests that ran
-- before keep the version that ran.
--
-- Rollback (forward-only): an earlier program brings web check 1.0.0 with it, and its web checks then fail as
-- "tool_failed", never as passed. A new version that sets the row back repairs that; no data is lost.
UPDATE security_tool SET version = 'psc-web-check-1.1.0' WHERE tool_id = 'psc-web-check';
