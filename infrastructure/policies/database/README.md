# Settings of the databases (increment 1.7 I1, part 17)

`parameters.json` holds the settings of the business and the checkpoint database (ADR-0024 rev 5). `modules/data` sends them to AWS;
its tests hold the list a second time, so a change needs both.

| Settings | Reason |
|---|---|
| `rds.force_ssl`, `ssl_min_protocol_version` | No connection without TLS 1.2 or newer |
| `password_encryption`, `rds.accepted_password_auth_method` | SCRAM only, no MD5 |
| `track_commit_timestamp`, `max_prepared_transactions` | The audit trail's restore procedure needs both (ADR-0017 amendment 2) |
| `idle_in_transaction_session_timeout` | An idle transaction would hold back the audit batches. The last line of defence: a session can change it for itself |
| `log_connections`, `log_disconnections` | Who was connected, and when |
| `shared_preload_libraries`, `pgaudit.log` | Changes of tables and roles are logged with their text, changed rows not at all. The setup job sets something else for `psc_owner` and `psc_master` |
| `log_min_messages` = `log` | **Errors and warnings of statements stay out of the log,** because PostgreSQL writes values into them: `invalid input syntax for type integer: "..."` |
| `log_statement`, `log_min_duration_*`, `log_min_error_statement`, `log_error_verbosity`, `log_parameter_max_length*`, `pgaudit.log_parameter` | No statement, detail or parameter in the log. Several of them matter only if errors were logged again |

`make db-settings-check` starts the PostgreSQL of our tests with every setting it knows. It then provokes errors, a slow statement and a deadlock with a synthetic value, and fails if the value reaches the log. **It cannot show** what RDS
accepts, nor anything about `pgaudit` and the `rds.*` settings, which plain PostgreSQL does not have.

**What still can reach the log**
- The text of a change to a table or role, which `pgaudit` writes. Migrations must not hold customer data. AWS says that passwords in them are masked.
- Names: databases, roles, addresses of clients.
- A message a program writes itself with level `LOG`.

**Not here:** the limits of single users, and the `pgaudit` settings of `psc_owner` and `psc_master`, whose changes are logged with table and number of rows but without text. The setup job makes them, and the extension `pgaudit` (`DatabaseRoles`, ADR-0024 rev 6).
