# Alarm specification (increment 1.7 L5)

| | |
|---|---|
| Status | **Specification only.** Nothing is deployed: the AWS account and exact regions (B-03) are open |
| Sources | ADR-0012 §7, ADR-0013, ADR-0017 (and amendment 1, rev 3), ADR-0021, ADR-0030 §2, SECURITY_ARCHITECTURE §2, NFR-AVL-01/02, NFR-OBS-05/06, THREAT_MODEL TM-53/TM-60, 1.3c review M6 (pack role guard), 1.7 L1 (session limits), 1.7 L4 (CRL revocation), RELEASE_GATES 7 and 22 |

These alarms are written so that either IaC tool can implement them as CloudWatch alarms or
EventBridge rules. The **Exists today?** column is honest about the signal behind each one.
- **Yes:** the code emits the signal.
- **Partly:** it is emitted but not exported, or exported but not aggregated.
- **Needs …:** an AWS service, or the gap listed at the end.

An alarm without a signal is a requirement on the code or on the account, not an alarm that can
be built yet.

## Conventions

- **Severity.**
  - **P1:** page the on-call SRE at any hour; security events also go to the security on-call.
  - **P2:** page in working hours, ticket otherwise.
  - **P3:** ticket only.
- **Missing data** is treated as **breaching** for every heartbeat or state alarm (a signal that
  stops is a failure, not silence). Log-count alarms are backed by the log-ingestion heartbeat
  O-01, so missing logs page instead of going quiet.
- **Regions.** Every CloudTrail/EventBridge rule is deployed in the primary **and** the DR region
  (KMS and most control-plane events are regional), plus the organisation trail for global
  services. For the CI and pack-signing accounts, whose keys serve every cell, C-11 runs in **every
  enabled region**: a key made in an unexpected region is what it must find.
- **KMS events must stay in the trail.** CloudTrail can be told to leave them out
  (`ExcludeManagementEventSources`). S-02, S-03, S-12 and C-11 all depend on that not being set.
- **Payloads.** Notifications carry only event name, event id, time, principal ARN and resource
  ARN, through an input transformer. They never carry encryption context, request parameters,
  tenant ids, secret names, certificate text or evidence (ADR-0013). Security alarms (S-, C-)
  are also copied to the log-archive account.
- **Tenant keys** are recognised from the key inventory (a lookup on the key ARN), because
  CloudTrail events cannot be filtered on `aws:ResourceTag`.
- Each alarm links to a runbook section. Runbooks not yet written are listed as gap G-01.

## Control-plane and identity (C-)

| ID | Signal | Exists today? | Condition | Severity | Action |
|---|---|---|---|---|---|
| C-01 | CloudTrail: `StopLogging`, `DeleteTrail`, `UpdateTrail`, `PutEventSelectors`; Config `StopConfigurationRecorder`, `DeleteConfigurationRecorder`, `DeleteDeliveryChannel`; GuardDuty `DeleteDetector`, `UpdateDetector` (disable); Security Hub `DisableSecurityHub` | Needs the organisation trail | Any event | P1 security | Detection is being switched off: treat as an active intrusion |
| C-02 | Organizations `DetachPolicy`, `UpdatePolicy`, `DeletePolicy`, `DisablePolicyType` | Needs the organisation trail | Any event | P1 security | SCPs (the tenant-key guard among them) are being weakened; match to an approved change |
| C-03 | CloudWatch Logs `DeleteLogGroup`, `DeleteLogStream`, `PutRetentionPolicy` lowering retention on security log groups (ADR-0017 rev 3) | Needs the trail | Any event | P1 security | Possible log destruction |
| C-04 | S3 on the audit-anchor bucket: `PutBucketPolicy`, `PutObjectRetention`, `PutObjectLockConfiguration`, any `DeleteObject` or `DeleteObjectVersion` (delete markers hide anchors), any `PutObject` without `If-None-Match: *`, `PutBucketLifecycleConfiguration`, `PutBucketVersioning` or `PutBucketReplication` (lifecycle rules and delete-marker replication can hide anchors), any request with `x-amz-bypass-governance-retention` (non-production uses governance mode, ADR-0017 §6) | Needs the log-archive account | Any event | P1 security | Audit anchors at risk |
| C-05 | S3 `PutBucketReplication`, `PutBucketPolicy`, `DeleteBucketPolicy`, `PutBucketVersioning`, `PutBucketLifecycle`, `DeleteBucketLifecycle`, `PutBucketEncryption`, `DeleteBucketEncryption`, `PutBucketPublicAccessBlock`, `DeleteBucketPublicAccessBlock`, `PutBucketOwnershipControls`, `DeleteBucketOwnershipControls`, `PutBucketCors`, `PutBucketNotification`, `PutBucketLogging`, `PutBucketInventoryConfiguration`, the metadata table calls and `DeleteBucket` on the quarantine, intermediate and evidence buckets. Also the account-level public access block. Confirm the event names in the dev account | Needs the trail | Any change outside an approved change | P1 security | Evidence could be sent to a foreign account, or the access rules, encryption or deletion of a bucket changed |
| C-06 | IAM `UpdateAssumeRolePolicy`, `AttachRolePolicy`, `PutRolePolicy`, `DetachRolePolicy` on `psc-core`, `psc-dlp-stage`, `psc-tenant-offboarding`, `psc-tenant-key-provisioner`, `psc-key-admin`, `psc-ci-image-signer`, `psc-ci-image-pusher`, `psc-pack-signing-service`, `psc-scanner`, `psc-parser-launcher`, `psc-parser-execution`, `psc-sweeper`, `psc-upload`, `psc-iac-deployer`, `psc-iac-plan`; and `CreateRole`, `DeleteRole` or `DeleteRolePolicy` on any of them | Needs the trail | Any event | P1 security | Assuming these roles grants tenant-key access (KMS README), lets someone sign images or packs for every cell, read, write or delete quarantined uploads, or change the buckets |
| C-07 | Root user sign-in or API call, including `AssumeRoot`; AssumeRole by an unexpected principal into the roles of C-06 (TM-53) | Needs the trail | Any event | P1 security | Identify and contain |
| C-08 | Break-glass or `psc_owner` database sessions (pgaudit, ADR-0017 §3, rev 3 (6)) | Needs pgaudit shipping | Any session outside a migration window | P1 security | Match to a ticket |
| C-09 | IaC drift on a guarded resource: SCPs, buckets, IAM roles above, the evidence pipeline's queues, NetworkPolicies (scheduled plan, `infrastructure/README.md` §4). KMS keys are not covered: see C-11 | Needs the drift job | Any drift | P1 security | Someone changed a control outside IaC |
| C-11 | CloudTrail on **service and signing keys** (tenant keys: S-02): `CreateKey`, `ReplicateKey`, `PutKeyPolicy`, `DisableKey`, `EnableKey`, `ScheduleKeyDeletion`, `CancelKeyDeletion`, `CreateAlias`, `UpdateAlias`, `DeleteAlias`, `CreateGrant`, `RevokeGrant`, `RetireGrant`, `DisableKeyRotation`, `TagResource`, `UntagResource`. **Which keys:** in the testing, CI and pack-signing accounts, any key. In core, any alias under `alias/psc/` and any key not in the tenant-key inventory, so an unknown key alarms too. Only exceptions: grants on the cell database key made through RDS, and `CreateKey` by `psc-tenant-key-provisioner` | Needs the trail | Any event, successful or denied, outside an approved run of a `kms` root | P1 security | The drift job (C-09) cannot read these keys (D-23), so this is the control that shows a change. An alias moved to another key, or a changed policy, means someone may sign tokens, jobs, images or packs |
| C-10 | GuardDuty and Security Hub findings, severity ≥ high | Needs the services | Any finding | P1 security | Triage |
| C-12 | S3 `DeleteObject` and `DeleteObjects` on the evidence bucket, successful or denied. Confirm in the dev account how both appear in the data events | Needs S3 data events on that bucket (cost to approve) and Core's upload outcomes | Any delete by another role; a delete by `psc-dlp-stage` that matches no failed or refused upload | P1 security | Evidence is being removed. S3 keeps the deleted version for 30 days; restoring it needs an approved policy change (`infrastructure/policies/s3/README.md`) |
| C-13 | SQS `SetQueueAttributes`, `AddPermission`, `RemovePermission`, `DeleteQueue`, `PurgeQueue`, `StartMessageMoveTask` and `CancelMessageMoveTask` on the evidence pipeline's queues (`infrastructure/modules/sqs`), successful or denied. Confirm in the dev account that CloudTrail records each | Needs the trail | Any event outside an approved change | P1 security | The policies decide who may feed the scan, parse and DLP stages (TM-65), and a purge loses uploads. Compare with the reviewed policy; apply it again |
| C-14 | **The parsers' network and tasks** (`infrastructure/modules/parser`): EC2 calls that open or change a path in the parsers' VPC (`AttachInternetGateway`, `AttachVpnGateway`, `EnableVgwRoutePropagation`, `CreateRoute`, `ReplaceRoute`, `CreateVpcPeeringConnection`, `AcceptVpcPeeringConnection`, `CreateTransitGatewayVpcAttachment`, `CreateVpcEndpoint`, `ModifyVpcEndpoint`, `AuthorizeSecurityGroupEgress`, `AuthorizeSecurityGroupIngress`, `ModifySecurityGroupRules`, `AssociateDhcpOptions`, `ModifyVpcAttribute`, `AssociateRouteTable`, `ReplaceRouteTableAssociation`); Route 53 Resolver calls that change its DNS Firewall (`Disassociate…`, `Update…`, `Delete…`, `CreateFirewallRule`, `ImportFirewallDomains`, `UpdateFirewallConfig`); ECS `RegisterTaskDefinition` for its family, and `RunTask` in its cluster by anyone but `psc-parser-launcher`, or with another subnet, command or task role than the module's (if CloudTrail shows these); EventBridge `PutRule` that matches ECS task events | Needs the trail | Any event outside an approved change | P1 security | The isolation of hostile files (TM-06), or the secrecy of the signed links, depends on these. Compare with the reviewed code; apply it again |
| C-15 | **The container registry** (`infrastructure/modules/registry`, CI account, every region, also those without a registry): ECR `SetRepositoryPolicy`, `DeleteRepositoryPolicy`, `PutImageTagMutability`, `PutReplicationConfiguration`, `PutRegistryPolicy`, `PutRegistryScanningConfiguration`, `PutImageScanningConfiguration`, `PutLifecyclePolicy`, `DeleteLifecyclePolicy`, `DeleteRegistryPolicy`, `PutAccountSetting`, `UpdateImageStorageClass`, `CreatePullThroughCacheRule`, `UpdatePullThroughCacheRule`, `CreateRepositoryCreationTemplate`, `UpdateRepositoryCreationTemplate`, `CreateRepository`, `DeleteRepository`, `BatchDeleteImage`, successful or denied; `PutImage` by anyone but `psc-ci-image-pusher` and `psc-ci-image-signer`; `ReplicateImage` from another region than the home. Confirm in the dev account that CloudTrail records each, and how replication appears | Needs the trail | Any event outside an approved change | P1 security | The registry decides what runs (TM-25). Compare the policy with the reviewed one; check the signature of every image pushed since; a deleted image may be needed for a rollback |

## Security alarms (S-)

| ID | Signal | Exists today? | Condition | Severity | Action |
|---|---|---|---|---|---|
| S-01 | Gauge `psc.security.role_guard.last_success`: epoch seconds of the last pack-role re-check that passed (`PackAdminRoleGuard`) | **Partly.** Registered in Micrometer, but not exported: no OTLP or CloudWatch registry yet (G-05) | **Minimum across Core pods** of `now − value` > 2 × `psc.db.role-check-interval` (default 5 min, so > 10 min); also fewer reporting pods than running pods; missing data breaching | P1 security | Someone changed database roles or grants, or Core cannot reach the database. Treat it as a possible privilege escalation until explained |
| S-01b | Core log ERROR lines starting `SECURITY: pack role check failed` / `SECURITY: owner role check failed` | **Yes** (log lines) | ≥ 1 | P1 security | As S-01, and faster than waiting for the gauge to go stale |
| S-02 | CloudTrail on a **tenant key**: `ScheduleKeyDeletion`, `CancelKeyDeletion`, `DisableKey`, `PutKeyPolicy`, `ImportKeyMaterial`, `DeleteImportedKeyMaterial`, `DisableKeyRotation`, `UpdatePrimaryRegion`, `CreateGrant`, `CreateAlias`, `UpdateAlias`, `DeleteAlias`, `TagResource`, `UntagResource`; and `ReplicateKey` **except** by `psc-tenant-key-provisioner` to `${dr_region}` (normal onboarding) | Needs CloudTrail | Any event, successful or denied | P1 security | ADR-0030 §2: only the two-person offboarding workflow may do this. Match it to an offboarding ticket and its second approver. Otherwise treat it as a key-compromise attempt. The action list goes beyond ADR-0030 §2 as approved (the amendment is pending, KMS README) |
| S-03 | CloudTrail `AccessDenied` caused by the tenant-key guard SCP | Needs CloudTrail and the SCP | Any event | P1 security | A principal tried a guarded action on a tenant key, or tried to use one without being Core or the DLP stage. Identify the principal from the transformed fields only |
| S-04 | Core log: `Kept the last good <listener> CRL` (WARN, `CrlRevocation`) | **Yes** (log line, once per refused file) | ≥ 1 | P2 | The published CRL file was refused: bad signature, other issuer, rollback, or unsupported extension |
| S-05 | Gauge per listener: CRL usable (0/1), `nextUpdate` and `thisUpdate` epoch seconds, refreshed on a timer whatever the traffic | **No** (G-07). Today there is only the transition log line `The <listener> CRL … is no longer usable` (WARN), logged once per pod and only when a request arrives | Usable = 0 on any pod, or `now > nextUpdate`; missing data breaching | P1 | Every pipeline or AI tool call gets 503. Fix CRL publishing. A log-count alarm would clear while the outage continues, so the state gauge is required |
| S-06 | Listener refusals by reason (`pipelineAuthentication`, `agentToolAuthentication`), including `certificate_revoked`, `untrusted_client_certificate`, `unknown_subject` and token reasons | **Partly.** Audited in PostgreSQL, but there is no counter (G-02) | `certificate_revoked` ≥ 1 in 15 min (P2 security); any reason > 20 in 5 min (P2) | P2 security | A revoked or unexpected workload is calling, or something is probing the internal listeners |
| S-07 | Bedrock: model-invocation logging enabled (AWS Config rule, ADR-0013 rev 3), or `PutModelInvocationLoggingConfiguration` called; inference outside the allowed geography or profile type (ADR-0024 §2) | Needs Config and CloudTrail | Rule non-compliant, or any call | P1 security | Disable it, or confirm the approved tenant-keyed destination |
| S-08 | Core log: `The <listener> CRL is past its next update … grace` (WARN, once) | **Yes** (log line) | ≥ 1 | P2 | CRL publishing is late; the grace (default 1 h) is running out before S-05 |
| S-09 | NFR-OBS-05 security events: authorization failures, kill-switch use, DLP blocks and guardrail violations | **Partly.** Audited; no metrics (G-08) | Rate above baseline, or any kill-switch use; alert within 5 min | P1/P2 | Per event type |
| S-10 | Network: Network Firewall drop and alert rate; NetworkPolicy deny logs; WAF block spikes | Needs the cell | Spike over baseline | P2 security | Probing or a compromised pod (L2) |
| S-11 | DNS: Resolver query logging, or DNS Firewall blocks, for names outside the allowlist from AI or evidence pods (TM-60) | Needs Resolver logging (DNS Firewall proposed) | Any blocked or unexpected domain | P1 security | Possible DNS exfiltration |
| S-12 | Tenant-key use from the DR region outside a drill, or a replica key whose policy or tags differ from the reviewed template | Needs CloudTrail and Config | Any | P1 security | Possible misuse of the replica, or a replica the SCP does not cover |
| S-13 | Testing: a security-group mismatch that blocked a job (ADR-0012 §7); emergency termination used | Needs the testing service (Phase 4) | Any | P1 security | Follow the testing incident runbook |

## Integrity and data-protection alarms (D-)

| ID | Signal | Exists today? | Condition | Severity | Action |
|---|---|---|---|---|---|
| D-01 | Audit batcher heartbeat (last successful run) and age of the oldest finished audit row not yet batched (as the verifier's `UNBATCHED_BACKLOG`) | **No** (G-03). The batcher also refuses to run outside local/test until the S3 Object Lock anchor adapter exists (`AuditBatchJob`; G-09) | Heartbeat older than 3 × `psc.audit.batch.interval` (default 5 min), or backlog older than 15 min; missing data breaching. Not "age of newest batch": a quiet chain writes no batch | P1 | Audit events are not being sealed |
| D-02 | Audit verifier result (ADR-0017 amendment 1; gate 7 needs 0 mismatches over 30 days) | **No** (G-04). The verifier exits non-zero | Any mismatch, or no successful run in 26 h | P1 security | Possible audit tampering: preserve evidence and follow the incident runbook |
| D-03 | S3 Object Lock anchor writes (log-archive account) | Needs the account and the adapter (G-09) | No anchor while D-01 shows batches being sealed | P1 | As D-01, and check the cross-account permissions |
| D-04 | Core log: `Audit anchor differs from its batch` (`AuditBatcher`) | **Yes** (log line) | ≥ 1 | P1 security | An anchor conflicts with a rebuilt batch: tampering, or a restore without the post-restore audit procedure (DR runbook) |
| D-09 | Audit restore activity (ADR-0017 amendment 2): batcher log `Audit chain <chain> is behind its anchors: restore detected`; any `audit_epoch` insert, by any role; the RDS/Aurora restore, promotion, failover and blue/green switchover events (EventBridge or organisation trail); any write under `restores/` in the anchor store (needs CloudTrail S3 data events on the anchor bucket, a cost item); the epoch not declared within the per-engine limit after restore completion (4 h proposed); writer-changing events that are forbidden for the audited database (blue/green, logical copy, restore from S3) | **No** (amendment 2 approved, not implemented) | Any event | P1 security | A restore is being declared, or the database is behind its anchors. Match the event to an approved DR procedure, or treat it as tampering |
| D-10 | Deletion of a cross-region snapshot copy or AWS Backup recovery point of the business or checkpoint database by any principal other than the lifecycle role; failed snapshot-copy or backup-copy jobs (ADR-0017 amendment 2, point 5) | Needs CloudTrail and AWS Backup events | Any event | P1 security | A deleted newest recovery point would let a later restore lose more than the bound allows |
| D-05 | Core logs: `Audit anchoring failed`, `Audit batching failed for chain`, `Audit batcher lock held elsewhere for … consecutive runs` (`AuditBatcher`); `Audit batch run failed` (`AuditBatchJob`) | **Yes** (log lines) | ≥ 1 in 15 min | P2 | The batcher is failing; D-01 will follow |
| D-06 | Evidence copy to the DR region (ADR-0024; NFR-AVL-05). **Not built; the method is open (ADR-0024 rev 4)** | Needs S3 replication metrics | Replication latency > 15 min, or failed operations > 0 | P2 | DR evidence is falling behind |
| D-07 | Cross-region snapshot copies of **both** the business and the checkpoint databases (ADR-0024, ADR-0021 rev 2) | Needs AWS Backup or RDS events | No completed copy within 60 min minus the copy time | P1 | The region-loss RPO of 1 h is at risk |
| D-08 | Messages older than 15 min in any dead-letter queue (NFR-OBS-06, LLD). Local queue (V23): gauges `psc.events.queue.dead{queue}` and `psc.events.queue.dead_oldest_age{queue}` (`EventBacklogMetrics`) | **Partly.** Local queue: registered in Micrometer, not exported (G-05). SQS: needs the SQS adapter, whose DLQ metrics replace these gauges | SQS, evidence pipeline (`psc-*-ingest-*-dead`): messages **increased** over 15 min, because nobody can replay or delete them yet and they stay up to 14 days. Other SQS queues: age of oldest DLQ message > 15 min. Local queue: `psc.events.queue.dead` **increased** over 15 min on any queue (dead messages are kept 90 days with no redrive yet, so an age condition would stay firing and hide new dead letters) | P2 | Stuck work: a consumer cannot handle these events. Find the cause from the `eventDeadLettered` audit events (queue, type, reason). Redrive or deletion of dead messages needs an operator procedure (G-01) |
| D-11 | Outbox relay lag (ADR-0002; V23): gauges `psc.events.outbox.unrelayed` and `psc.events.outbox.oldest_age` (age of the oldest unrelayed outbox event, all tenants), and the heartbeat `psc.events.backlog.last_success` | **Partly.** Registered in Micrometer, not exported (G-05) | **Maximum across Core pods** of `psc.events.outbox.oldest_age` > 5 min; or no Core pod has read the backlog recently: `now −` the **maximum across pods** of the heartbeat > 3 × `psc.events.metrics-interval` (default 30 s, so > 90 s). The aggregates are database-wide, so one reading pod is enough; the heartbeat is NaN (no data) until a pod's first read; missing data breaching | P2 | The relay has stopped or cannot keep up: domain events are written but not delivered. Check the `Domain-event job failed` warnings, the `psc-events` pool and the `psc_events` credential |
| D-12 | Consumer lag (V23): `psc.events.queue.ready_oldest_age{queue}`, how long the oldest deliverable message of an active tenant has been waiting (messages under a lease, in backoff or of an inactive tenant are not counted) | **Partly.** Registered in Micrometer, not exported (G-05) | **Maximum across Core pods** > 15 min on any queue | P2 | The dispatcher for that queue has stopped or is failing every attempt; messages will dead-letter at the sixth receive (D-08) |
| D-13 | Sweep for stuck uploads (FR-ING-09, ADR-0010 amendment 10; V25): gauges `psc.evidence.cleanup.oldest_age` (age of the oldest upload whose original and parser output are not confirmed deleted), `psc.evidence.cleanup.due`, the heartbeat `psc.evidence.cleanup.last_success`, and the counter `psc.evidence.uploads.expired`. Core measures these, so a sweeper that does not run is seen too | **Partly.** Registered in Micrometer, not exported (G-05) | **Maximum across Core pods** of the oldest age > 20 h; > 24 h: the limit is broken. Heartbeat, maximum across pods, older than 3 × `psc.housekeeping.interval` (default 1 min); missing data breaching. The counter, **summed** across pods, increased over 15 min | P2; oldest age > 24 h is P1 security | Uncleaned files: look for `ALERT sweep` lines of the sweeper, its certificate, and its role's access to the two buckets. S3's one-day rule still deletes them within about two days. Expired uploads: a stage or queue is stuck or behind; the users must upload again (see D-08) |

## Availability and capacity alarms (A-)

| ID | Signal | Exists today? | Condition | Severity | Action |
|---|---|---|---|---|---|
| A-01 | Synthetic probe of portal and core APIs, every minute from two locations (NFR-AVL-01) | Needs the probes | 2 consecutive failures from both locations | P1 | Follow the availability runbook |
| A-02 | HTTP 409 `CONCURRENT_UPDATE` (customer API) and `CONFLICT` (tool listener) from lock timeouts (1.7 L1) | **Partly**: WARN log `Database lock not available` | > 20 in 5 min | P3 | Lock contention, or a long migration (`MigrateMain` has no lock timeout; see L1 debt) |
| A-03 | HTTP 5xx rate on Core listeners, statement timeouts (57014) included | Needs ALB and OTel metrics | > 1 % of requests over 5 min | P2 | Check database load and long statements |
| A-04 | RDS: free storage, CPU, replica lag. Aurora: CPU, replica lag, volume bytes against the planned limit | Needs the database (HLD-O7) | Storage < 20 % (RDS); CPU > 80 % for 15 min; lag > 60 s | P2 | Capacity |
| A-05 | AI workflow success rate (NFR-AVL-02) | Needs a metric (G-08) | Below 99.5 % over 1 h | P2 | Check the model provider and the AI service |
| A-06 | Evidence workers cannot do their work (ADR-0010 amendments 11 and 12): log lines that begin with `ALERT parser:` (a task refused its settings, the tasks of several tenants could not work, an old task was still running, old tasks cannot be looked for) or `ALERT stage`, and `ALERT a dependency is not ready` | **Yes** (log lines) | ≥ 1 | P2 | Uploads fail or wait. Check the parser task's settings and network, or the memory limit of the stage's pod |
| A-07 | Parser tasks started per hour in a cell, from CloudTrail `RunTask` (ADR-0010 amendment 12), compared with the uploads scanned | Needs the trail and a baseline | More than twice the uploads (each may have two tasks), or above the cell's agreed limit | P2 | Tasks are failing and repeated, someone starts tasks past the launcher, or a tenant floods the cell. Each task costs money |

## Observability itself (O-)

| ID | Signal | Exists today? | Condition | Severity | Action |
|---|---|---|---|---|---|
| O-01 | Log-ingestion heartbeat per workload (a periodic log line or the ADOT pipeline metrics) | Needs the collector | No data for 5 min; missing data breaching | P1 | Every log-based alarm above is blind |

## Gaps (code or runbook work these alarms need)

- **G-01.** Runbooks for every alarm above, other than DR (`DR_DRILL_RUNBOOK.md`).
- **G-02.** A counter for listener refusals by reason, using low-cardinality reasons only and no
  certificate text.
- **G-03.** A batcher run heartbeat and an unbatched-backlog gauge.
- **G-04.** A verifier result metric or event.
- **G-05.** A metrics exporter for Core (OTLP registry or the OTel Java agent, ADR-0013), plus:
  - min-across-pods aggregation and a count of reporting pods;
  - a test that `psc.security.role_guard.last_success` arrives in CloudWatch under the agreed name.
  - the same for the gauges of D-08, D-11, D-12 and D-13 (`psc.events.*`, `psc.evidence.cleanup.*`; each Core pod reports
    the same database-wide aggregates, so the alarms take the maximum across pods).
- **G-06.** EventBridge input transformers and the tenant-key inventory lookup (S-02, S-03, S-12, C-11).
- **G-07.** CRL state gauges per listener, refreshed on a timer whatever the traffic (S-05).
- **G-08.** Metrics for the NFR-OBS-05 security events and the AI workflow success rate.
- **G-09.** The S3 Object Lock anchor adapter, and the batcher as its own deployment (1.3b "stays
  for 1.7").
