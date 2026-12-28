# ADR-0024 — Regional cells, tenant keys, disaster recovery and honest deletion

| Status | Proposed · 2026-11-30 (resolves AR-06, AR-07, AR-30) |
|---|---|
| Sources | P09-S47, P09-S49, P15-S69 #22, M-01, M-05, B-03 |

**Decision.**
1. **Regional cells.** The deployable unit is a **cell**: the complete stack in one region. A small **global tenant directory** (tenant id → home cell, residency geography; no customer content) routes users. Launch with one cell; residency is enforced by placing a tenant in a cell inside its geography.
2. **Model geography.** Tenant model policy lists an allowed **geography** and the permitted Bedrock inference-profile types: in-region, geographic cross-region (same geography), global. **Global is denied by default.** B-03 must confirm that the required Claude models are available within each launch geography before HLD sign-off.
3. **Keys.** Per-tenant KMS multi-region keys with one replica in the cell's DR region (same geography). Crypto-shred schedules deletion of primary and replica.
4. **DR targets (proposals).**

| Failure | Mechanism | RTO | RPO |
|---|---|---|---|
| AZ / component | Multi-AZ RDS/Aurora, EKS across 3 AZs | 1 h | ≤ 15 min (PITR); near zero for Multi-AZ |
| Region loss | Cross-region snapshot copy hourly + S3 cross-region replication (evidence bucket only) under replica keys; IaC rebuild | 12 h | 1 h (≤ 1 min if Aurora Global Database is chosen at Step 7, HLD-O7) |

5. **Identity DR.** Federated users are unaffected after the pool is rebuilt and IdPs re-registered from configuration in IaC. Local users must reset passwords and re-enrol MFA (Cognito cannot export password hashes); this is stated in the customer DR runbook.
6. **Deletion attestation** states the actual sequence: (a) logical deletion of all rows and partitions; (b) crypto-shred of the tenant keys (primary and replica) after the 7-day minimum KMS waiting period; (c) expiry of snapshots and backups within 35 days; (d) audit metadata retained per ADR-0017. The attestation gives the date by which no copy remains.
7. **DR drill** (restore into the DR region using replica keys) is a **Phase 1 exit criterion**, because key and backup design is fixed in Phase 1.

**Alternatives.** Single-region keys with re-encryption on copy (more moving parts); active-active multi-region (post-GA).
**Cost.** Replica keys, snapshot copies, replication; Aurora Global optional.
**Requirement impact.** FR-TEN-02, FR-TEN-05, NFR-AVL-03/04/05, NFR-PRV-01/04.

**Rev 2 · 2026-11-30 (SR-15).** DB snapshot copies to the DR region use the cell's DR database key (not per-tenant replica keys). The deletion attestation therefore states: tenant-key crypto-shred for objects, secrets, encrypted columns, checkpoints and traces; database backup expiry within 35 days for everything else.

**Rev 3 · 2026-12-22 (D-21, B-03).** Customers are expected in Europe, the USA, India and the Middle East. The first cell is in Europe. What each geography needs, from AWS pages read on 2026-12-22 (`../planning/PHASE1_DECISION_BRIEF.md`):

| Geography | Fits this design | Before a cell can be built there |
|---|---|---|
| Europe (first) | Yes | The regions below |
| USA | Yes | Nothing in the design |
| India | No | It has two AWS regions, and D-19 needs a third for the audit anchors: an ADR-0017 amendment with a security review. Legal advice on payment-data storage |
| Middle East | No | Bedrock lists no Claude profile that stays in the geography, only global routing, which decision 2 denies by default. The regions are also in different countries (UAE, Bahrain, Israel), so country-level residency leaves no in-country DR region |

*Proposed, not decided:* primary `eu-central-1` (Frankfurt), DR `eu-west-1` (Ireland), third region for the audit anchors `eu-north-1` (Stockholm). All three are in the EU and list EU profiles for Claude Opus 5.5 and Sonnet 5.5. Confirm the profile's destination regions, service availability, quotas and prices first.

**Middle East customers.** Until a cell exists there, a tenant can be placed in the European cell only if its contract and local law allow hosting outside its country. That is a legal question for each customer, not a technical default. No tenant is moved to global inference to work around it.

**Rev 4 · 2026-12-24 (evidence storage module). Open: how evidence reaches the DR region.** S3 cross-region replication
under replica keys, as decided above, cannot be built as designed:
- The tenant-key policies and the guard SCP let only Core and the DLP stage use tenant keys. A replication role would be refused.
- S3 can pick the matching replica key by itself, but the documentation of our pinned AWS provider (6.75.0) does not
  offer that setting. AWS does not document whether the copy keeps the `tenant` and `purpose` encryption context,
  which the key policies need.

`modules/s3-evidence` therefore sets up no replication, and NFR-AVL-05 is not met across regions. Two ways out, to be
decided before the gate 22 drill:

| Option | For | Against |
|---|---|---|
| A replication role | S3 does the copying and reports its delay | One role could decrypt every tenant's evidence. Key policies, SCP and both linters change. Context behaviour must be proven first |
| **The DLP stage writes a second copy** (recommended) | The replica-key policy already allows it, and no role gains access to evidence | We build the retries, the backlog alarm (instead of D-06) and the deletion of both copies |

**Rev 5 · 2026-12-27 (HLD-O7 decided, D-28).** Points 1 to 5 were approved by the product owner with the plan. Three additions came with the implementation and its security review and were confirmed by the product owner the same day:
point 5 leaves errors out altogether, where the plan said short errors; point 6; and the conditions below. Point 7 applies decision 6(c), which was already approved. The databases of a cell:
1. **RDS for PostgreSQL, Multi-AZ instances,** one for business data and one for checkpoints (ADR-0021 rev 2). Not Aurora Global: RDS is expected to meet the approved limit of 1 hour at lower cost.
2. **The copy in the DR region comes from RDS's own backup replication,** not from an hourly snapshot copy. RDS copies snapshots and transaction logs there as they become ready, encrypted with the DR region's database key, so a restore
   can go to a point in time. AWS states no delay. The gate 22 drill measures whether 1 hour holds; if it does not, this decision is opened again.
3. **Backups are kept for 35 days in both regions,** which is AWS's maximum and the limit of decision 6(c).
4. **Every environment gets the same protection.** Only the size differs. Non-production costs more, but the drill then tests the real thing.
5. **The database log holds no statement that reads or changes rows, and no error text.** Changes of tables and roles are logged with their text. PostgreSQL writes values into its error messages, so errors of statements are left out of the log altogether, warnings too. Connections and refused logins stay in.
   AWS's analysis of queries stays off, because it stores their text. The price: faults are harder to find, and **a refused access inside the database is recorded nowhere** if somebody uses a service's login with a program of their own (TM-66).
6. **A database's name carries a generation,** which goes up at every restore, because the audit programs tell databases apart by their address, and the batcher also by AWS's resource ID (ADR-0017 amendment 6).
7. **The last snapshot of a deleted database never expires by itself.** `psc-backup-lifecycle` must delete it, and any other manual snapshot, within the 35 days of decision 6(c). No alarm checks this yet.

*Not met yet:* the copy is not unchangeable (NFR-AVL-09). The organisation rules let only `psc-backup-lifecycle` delete backups or stop the replication. A locked AWS Backup vault follows.

*Conditions before the first customer data:*
- The job that creates the database roles first creates the extension `pgaudit` and sets `pgaudit.log` to `ddl,role,write,misc` for `psc_owner` and `psc_master`. Until then their sessions leave only connections and changes of tables and roles, **not changed rows**. It also decides whether their
  statements may be logged with text, which can hold values.
- An alarm on connections by an unexpected user or address, and on every connection of `psc_master` (C-08).
- Core logs a database error with its code only. Today it logs the whole exception for most of them, and PostgreSQL puts values into it.
- Only an emergency role may read the master password, and each reading raises an alarm.

*Confirm in the dev account:* that RDS takes every setting in `policies/database/parameters.json`; that the deployer can use the database key through RDS in both regions; that the replication works with our key policies; its delay; and what happens to the copies when the source database is deleted.

**Rev 6 · 2026-12-28 (the users of the business database, D-30).** Approved by the product owner: points 1 and 2 as separate answers, the others with the plan. `DatabaseSetupMain` sets up the business database, before the first
migration and after a change of its list of users (`DatabaseRoles`). `check` compares and changes nothing; `apply` makes what is missing. What should not be there is reported and never removed: users who can log in, their rights over the server, memberships (also through a group of a group), settings, owners, extensions, other schemas and databases, rights given in advance, rights of everybody on tables, columns and functions with the owner's rights, and who may call the function that reads every tenant's evidence metadata.
1. **Every program of Core logs in with its AWS role.** No program has a database password (ADR-0021 rev 4).
2. **What `psc_owner` and `psc_master` change is logged without the statement:** who, when, which table and kind of change, how many rows. This holds for their changes of tables too, because `pgaudit` knows only one switch. For migrations the text is in Git; for
   `psc_master` it is missing. For everybody else, changes of tables and roles keep their text (rev 5, point 5).
3. **Only `psc-database-setup` may read the emergency password,** in core accounts by organisation rule (ADR-0014 amendment 4). Every reading raises alarm C-16, also this job's own.
4. **`psc_pack_admin` cannot log in.** It exists only because functions name it.
5. **Every user has a limit on the length of a transaction:** 5 minutes for Core, its admin port and the event relay, 10 minutes for the batcher and the verifiers, 1 hour for migrations and the restore tool. The other limits are Core's.
6. **No superuser is needed.** `psc_master` becomes a member of `psc_owner` inside one transaction and leaves before it ends, so the membership is never visible to others. A run that breaks off leaves at most the empty database behind. If somebody else gave `psc_master` this membership, the job changes nothing and reports it.
7. **The job looks up names only among PostgreSQL's own,** because the owner of the database could otherwise make it run their code with the rights of `psc_master`. A person who logs in as `psc_master` by hand must do the same: `SET search_path = pg_catalog, pg_temp`, given with the connection (`PGOPTIONS`) and not afterwards.

*Met of the conditions of rev 5, in code and not on AWS yet:* the extension and the log settings; the one role for the emergency password, and its alarm. *Still open:* the alarm on connections (C-08), and Core logging database errors with their code only.

*What this does not do*
- **The other programs cannot log in on AWS yet.** Core, the migrations, the verifiers and the restore tool need code for it, and the organisation rule lets only the batcher in. Each role is added there together with its code.
- **The checkpoint database** needs its own job, and how the AI service logs in is open.
- **It does not compare which user may use which table, column or function,** nor the policies of row-level security. Those come from the migrations. A later `GRANT` to one user goes unnoticed, except on the function named above.
- **The log of `psc_master` very probably does not say whose rights it changed,** because the statement is missing and a user is no table; what it reads is not logged at all. It may hand out every user we created, so it could make itself `psc_provenance_reader` and read the evidence metadata of all tenants.
  V24 checks this only when it runs, `check` whenever it runs.
- **`psc_master` can change its own log settings.** C-08 must report its connections.
- **The limits are defaults.** A session can change its own. They stop a program that hangs, not a hostile one.
- **The lock functions stay open to every user.** They belong to AWS's superuser, so we very probably cannot close them. A user that holds the batcher's lock shows as a backlog.
- **The history will outgrow the audit verifier's 10 minutes,** because it reads everything in one transaction. It then ends with an error, not with a wrong result. It needs parallel reads before that.
- **After a restore** only `check` may run before the epoch row, and its login counts as a foreign session (drill runbook, 3h).

*Confirm in the dev account, before customer data:*
- That `psc_master` may set `pgaudit.log_statement`, `log_rows` and `log_relation` for single users. AWS describes this only for `pgaudit.log`. If it is refused, the job stops with an error, and the settings would have to hold for the whole server.
- That the log then really holds no statement text, and what it says about a `GRANT` of a role. The PostgreSQL of our tests has no `pgaudit`, only a stand-in for its settings.
- Which rights and memberships `rds_superuser` brings (Core's guard of the pack tables checks them), and which users of AWS's own may log in. The job accepts only `rdsadmin`.
- That AWS itself gives no rights in advance, no rights on settings to everybody and no membership to `rds_iam`. `check` would report them for ever.
