# ADR-0013 — OpenTelemetry → ADOT collector → CloudWatch/X-Ray with scrubbing

| Status | Proposed · rev 2 · 2026-11-30 (AR-06, AR-22, AR-29 applied); amendment 1 (Bedrock data retention) approved 2026-12-26; amendment 2 (CloudTrail and its alarms) approved 2026-12-27; amendment 3 (GuardDuty) approved 2026-12-27; amendment 4 (Security Hub) approved 2026-12-27 |
|---|---|
| Sources | P03-S11, P12-S62, NFR-OBS-01…06 |

**Decision.** OTel SDKs in Java, Python and the portal; ADOT collectors run a scrubbing processor whose regex set is **generated from the versioned DLP rule definitions** (ADR-0010) as a secondary control; payload bodies are never exported. Tenant id and correlation id are standard attributes. LLM prompts and responses are **not** exported to observability. They go to an **LLM trace store**: a Core-owned PostgreSQL table set with FORCE RLS, content encrypted with the tenant data key, retention 30 days. **Platform security logs** (authentication, authorization decisions, admin actions, tool authorizations, testing control events) are retained **12 months, with 3 months immediately searchable** (aligned with PCI DSS Requirement 10 log-retention practice — confirm against the licensed standard, B-01), and shipped to the log-archive account.
**Alternatives.** Third-party APM (sub-processor); self-hosted Prometheus/Grafana.
**Security / Compliance.** No evidence in logs; LLM traces under tenant keys (crypto-shred applies).
**Cost.** CloudWatch ingestion; sample traces, keep error traces.
**Requirement impact.** P12-S62, NFR-SEC-12.

**Rev 3 · 2026-11-30 (SR-24).** Bedrock **model-invocation logging** is kept disabled by an SCP/Config rule (or pointed only at a tenant-keyed, access-controlled destination after approval). Tracing SDK environment variables for external SaaS (e.g. LangSmith) are blocked by a CI check and a Network Firewall deny. The LLM trace store is readable only by the AI evaluation pipeline on synthetic tenants and by JIT, tenant-approved support sessions; every read is audited.

**Amendment 1 · 2026-12-26 (approved by the product owner, with the plan of the organisation rules).** Bedrock has a second setting that keeps requests, besides logging: **data retention**.
- **Rule.** In every platform account nobody can switch request logging on. Data retention can only be set to `none`, on both endpoints (`bedrock` and `bedrock-mantle`), and nobody can set up
  storage for retained data (`infrastructure/policies/scp/platform.json`). The alternative in rev 3, a tenant-keyed logging destination, would now need a change of this rule.
- **Why.** Requests are kept only in our LLM trace store, under the tenant's key. A copy at AWS would not become unreadable when a customer leaves.
- **Consequence.** By AWS's documentation, Claude Opus 5.6 and Claude Fable 5, 5.1 and 5.2 are not available under `none`, because AWS keeps their inputs and outputs for up to 30 days. Allowing them
  is a separate decision, with customers informed.
- **Precondition for the first real request.** The rule sets nothing, and an account starts with what the model prescribes (`inherit`). Retention must be set to `none` in every account and region used, on both
  endpoints; alarm S-07 checks it. Creating a Bedrock project must name `none` explicitly.
- **Not covered:** Bedrock features that store content as their purpose, such as sessions, agent memory, batch jobs, files and knowledge bases. We use none of them.
  The `bedrock-mantle` endpoint may also store the response of an ordinary request; a request there must switch that off. What `none` does to them is not known;
  using one needs its own decision.

**Amendment 2 · 2026-12-27 (approved by the product owner, with the plan).** The organisation's CloudTrail record and the alarms on it. Code and tests exist; nothing is created on AWS, which needs a separate approval.
1. **One trail for the whole organisation,** in the management account (`modules/org-trail`). It records every account and region, KMS included, and writes to the locked bucket of ADR-0017 amendment 4.
   Its home region must be one that AWS enables in every account by default; from any other, accounts without that region would send nothing.
2. **The alarms stand in one place.** The trail also sends its events to a log group beside it, kept for 90 days. Filters count the events of each alarm, and the first event raises it. The filters are
   reviewed data (`infrastructure/policies/detection/alarms.json`). The linter fails if a call that an organisation rule guards has neither an alarm nor a stated reason.
3. **A message names the alarm, not the person.** Who did it stands in the log group. The most serious signals have an alarm of their own, so that a harmless
   one does not hide them. Everything goes to one topic, `psc-alarms-p1-security`. Who receives it is entered by hand and is not in the repository.
4. **Object events cost extra,** so only three kinds are recorded: writes to the audit-anchor buckets, deletions in the evidence buckets, and changes in the trail's own bucket except CloudTrail's plain writes. This decides the open cost item of ADR-0017 amendment 4: about one cent per tenant and month.
5. **No key of ours** on the trail or the topic (D-26). The log group uses AWS's own encryption as well.
- **Alternative: EventBridge rules.** Faster, but needed in every account and region, and a forgotten region would be blind. CloudTrail Lake is closed to new customers.
- **Price.** CloudTrail delivers after about five minutes on average, without a guarantee. So these alarms do not promise the five minutes of NFR-OBS-05, whose events come from Core itself.
- **Cost, estimated.** $10 to $20 a month at first: 18 metrics, 19 alarms, and $0.50 per GB of log intake, which grows with use.
- **What the log group holds.** Every management event of every account: names of people and roles, IP addresses, tenant IDs in object names and in the encryption context of keys, and possibly the parser's
  signed links (valid for 15 minutes; to check before the first real file). Whoever may read logs in the management account can read it. Only the on-call and the platform's security team should.
- **Residuals.** Whoever controls the management account can switch all this off. CloudTrail does not send events over 256 KB to a log group. An alarm that is on sends no second message. Event names and
  filters are tried in a test organisation first (`infrastructure/policies/detection/README.md`).
- **Later:** GuardDuty (amendment 3), Security Hub (amendment 4), network flow logs, DNS logs.

**Amendment 3 · 2026-12-27 (approved by the product owner, with the plan).** GuardDuty and its alarm C-10. Code and tests exist; nothing is created on AWS, which needs a separate approval.
1. **A security account of its own** manages GuardDuty and receives all findings (`modules/guardduty`). It holds no customer data. AWS advises against the management account, and people who handle findings should not
   work beside the locked audit record.
2. **All 17 regions that AWS enables by default, and every account,** also future ones. Regions that must be switched on are added by an input.
3. **Every optional protection is named,** because AWS switches on almost all that nobody mentions. On: S3, EKS audit records, database logins, Lambda network. Off: the use of data in databases (needs a privacy decision),
   disk malware scan (AWS copies disks into its own account), runtime monitoring (AWS's program beside ours; to decide with the cluster module), AI protection.
4. **The AI analyst stays off.** It is a preview and may process findings in other regions of the same geography. AWS has no setting for member accounts, but only the administrator can start an analysis. So it is off in the security
   account, and the organisation rule `platform.json` forbids starting one, for everybody in the platform's accounts. The same rule forbids malware scans of disks
   and files, which could otherwise be started one by one, and leaves the export of findings to `psc-iac-deployer` and the management account (both decided 2026-12-27, extending ADR-0014 amendment 1).
5. **AWS may not use our data to improve its AI services.** GuardDuty is on the list of services that may, unless the organisation objects. `modules/org-detection` objects, for every such service.
6. **One alarm, for severity 7 and more.** Each region passes such findings on to the home region, and one rule there reports them. The message holds six fields and nothing about people, addresses or resources.
7. **No key of ours on the topic** (D-27).
- **Security Hub follows in amendment 4,** with the recorder of settings that its own checks need. It would only add an overview now. Its core is free since 2026-12-16, but a setup that names no plan gets the paid one.
- **Cost, estimated** from AWS's US example prices: $30 to $80 a month at first, growing with use. The first 30 days are free per account and region.
- **"Off" holds for accounts that join.** It switches nothing off in an account that already had GuardDuty, and the management account may need it switched on by hand first. Those are checked by hand (`infrastructure/README.md`).
- **Residuals.** GuardDuty reads names, addresses and the names of objects, which contain tenant IDs, and keeps findings for 90 days. A protection that AWS adds later may be on until somebody reads AWS's list again.
  A message that fails is noticed by nobody. An administrator of the security account can change rule and topic, which raises C-01b.

**Amendment 4 · 2026-12-27 (approved by the product owner, with the plan).** Security Hub compares the settings of every account with two sets of checks, and alarm C-10b reports the critical failures. Code and tests exist; nothing is created on AWS, which needs a separate approval.
1. **The security account manages it,** as it does GuardDuty (`modules/org-detection`, `modules/security-hub`). The findings of all accounts and regions arrive in its home region.
2. **Only the regions we use:** the home region, the regions of the cells, and N. Virginia, where AWS keeps global services. GuardDuty still watches every region.
3. **Two sets of checks:** AWS Foundational Security Best Practices and AWS's set for PCI DSS v4.0.1. Checks that AWS adds later are on by default.
4. **The plan without charge, named for every region** in a policy for the whole organisation. A setup that names no plan gets the paid one.
5. **Security Hub brings its own recorder of settings.** We set up no AWS Config: no bucket, no history of older settings, no rules of our own.
6. **Seven checks are off,** because they would fail by our own decision: CloudTrail.2 (D-26), GuardDuty.7, .8, .11, .12 and .13 (amendment 3), and KMS.5 (next point).
   The checks for Inspector and Macie stay on and fail visibly until those two services are decided.
7. **AWS Config gets no read access to our keys.** This settles the point left open by D-23. C-11 on CloudTrail stays the way to notice a changed key. KMS.5 looks for public keys, and fails for every key that Config cannot read; the linter of the key policies refuses such a policy. Neither sees a key that `psc-tenant-key-provisioner` creates with another policy; that needs S-12.
8. **C-10b fires only for a failed check of severity critical,** over the topic of C-10. It repeats until the check passes or somebody marks the finding as handled. The message holds the check's number, severity, account, region and time, and no resource. What GuardDuty passes to Security Hub is left out, because C-10 reports it.
- **Older way of central configuration.** AWS recommends a newer policy type, which the provider 6.75.0 cannot create yet ([open request](https://github.com/hashicorp/terraform-provider-aws/issues/51236)). The reviewed file stays the same if we change over.
- **Alternatives.** AWS Config of our own: a history and rules of our own, but a bucket and a recorder per account and region, and AWS Config cannot deliver into a bucket with default object lock. All 17 regions: more cost for regions where only GuardDuty would ever find anything.
- **Cost, estimated** from AWS's US example prices for about 9 accounts in 5 regions: $70 to $260 a month. It assumes that recorded settings are charged, which AWS does not say clearly. Every parser task creates a network interface that is recorded, so uploads add a little.
- **To try first.** AWS's user guide says that the recorder comes with the plan without charge; its FAQ ties it to the paid one. **If it does not come, all checks that need it give no result,** and we decide again between the paid plan and AWS Config of our own.
- **Residuals.** AWS checks neither whether Bedrock keeps requests (S-07) nor the copies of tenant keys (S-12); both need a small check of our own. A new critical check can raise an alarm without a change of ours. Findings are deleted after 90 days, 30 once archived.
  A finding can be silenced by its status or by a lower severity. AWS lets an account do that to its own findings, so whoever made a wrong setting can also silence its report. That raises no alarm. Forbidding it outside the security account would change the organisation rules; to decide.
  Switching Security Hub on by hand in another region is not forbidden, but raises C-01b. C-10b sends one message per resource and shares its topic with GuardDuty, so many failures can bury an attack; the paging service must tell them apart.
- **What the findings hold.** Names of resources, which contain tenant IDs (secrets are named by tenant). They are copied from every region into the home region, and AWS Config records settings in each region. Whoever may read Security Hub in the security account can read them.
  **To decide before a second geography is used:** whether such names may be copied to another one (ADR-0024). Until then the home region lies in the geography of the first cell.
- **AWS's score is not ours.** It is no PCI DSS result of the platform or of a customer, and is never shown to one.
