# Detection: alarms on CloudTrail, GuardDuty and Security Hub

What raises an alarm, and the policies of the trail (ADR-0013 amendment 2). `modules/org-trail` turns each rule of `alarms.json` into a filter on the trail's log group
in the management account. `make infra-check` checks the files; `make iac-check` checks what the module makes of them. What to do on an alarm is in `documentation/operations/ALARMS.md`.

| File | What |
|---|---|
| `alarms.json` | The alarms by their IDs in ALARMS.md, with their rules. Its first lines explain the members of a rule |
| `trail-role-trust.json`, `trail-role-permissions.json` | `psc-trail-delivery`: CloudTrail takes it, for our trail only, and writes to that log group only |
| `topic.json` | Only this account's `psc-trail-` alarms may send to the topic |
| `guardduty.json` | GuardDuty (ADR-0013 amendment 3): regions, every optional protection with the reason why it is on or off, the severity that raises C-10, and the message. `modules/guardduty` applies it |
| `findings-topic.json` | Only event rules of the security account may send to the findings topic |
| `forwarder-role-trust.json`, `forwarder-role-permissions.json` | `psc-findings-forwarder`: the rules `psc-findings-forward` take it, and it may only send events to the home region's bus |
| `ai-opt-out.json` | AWS may not use our data to improve its AI services. `modules/org-detection` attaches it to the whole organisation |
| `security-hub.json` | Security Hub (ADR-0013 amendment 4): the sets of checks, the checks switched off with the reason, the severity that raises C-10b, and the message. `modules/security-hub` applies it |
| `security-hub-plan.json` | Security Hub in the regions we use, with the plan without charge for every region. No account or unit may change it. `modules/org-detection` attaches it to the whole organisation |
| `manifest.json` | Placeholders; the regions where the trail, the findings topic and Security Hub's home may live; calls that no alarm sees, with the reason |

- **Refused attempts count too.** AWS often leaves out the details of a refused call, such as the name of the role. So C-06 also fires on every
  refused IAM change without a role's name. For `AssumeRole` (C-07) and files under `restores/` (D-09) that would be constant noise: there a refused attempt may go unseen, unless S-03 reports it.
- **An exception is exact:** one role name or one call, never a pattern. It holds for roles only: a user of that name is not excepted.
  A role of the same name in another account would be excepted as well; creating it raises C-06.
- **Approved changes raise alarms too.** They are compared with the change by hand.
- **To add an alarm:** its row in ALARMS.md, its rules here, a sample event in `tests/test_detection_policy_lint.py`.

## Rules the linter enforces (`ci-cd/scripts/detection_policy_lint.py`)

- Every call that an organisation rule guards, the tenant-key guard included, and every call that an alarm's row in ALARMS.md names, is seen by a rule or stands in `notCovered` with a reason.
- A filter has at most 1,024 characters. There are at most 100 filters, five of them with a regular expression, two in one filter. These are AWS's limits.
- The policies are exactly the ones the linter holds.
- `guardduty.json` names every protection on AWS's list of 2026-12-27, switched as decided, and the message has the six approved fields. **Read AWS's list again** (`API_DetectorFeatureConfiguration`) at every provider update: a new protection may be on by default.
- `security-hub.json` holds the decided sets of checks and switches off exactly the seven decided checks, each with a reason. The message has the five approved fields. `security-hub-plan.json` names the plan without charge.
- No alarm may disappear, and a rule with a condition does not count as cover for a guarded call. One exception: C-01b leaves out changes to Security Hub's findings in the security account, where they are daily work. That rule must be exactly the one the linter holds.
- The tests send sample events through the text of every filter. The events follow AWS's documentation and the evaluator is ours, so neither shows what AWS really does.

## Not covered

- **Events over 256 KB.** CloudTrail does not send them to a log group. They are in the bucket.
- **Speed.** CloudTrail delivers after about five minutes on average, without a guarantee. An event that arrives more than half an hour late may raise no alarm.
- **A second event while an alarm is on** sends no message. An alarm stays on for up to half an hour after its last event.
- **The management account itself.** Whoever controls it can switch off the trail and the alarms. The attempt raises C-01, if the message still gets out.
- **Delivery into the bucket.** T-01 watches the log group only.
- **The security group of a running network interface** (`ModifyNetworkInterfaceAttribute`). The cluster's network changes it all the time.
- **Object calls on a bucket that nobody named to the module.** Its output `watched_buckets` lists the ones it watches.
- **A finding whose message fails.** EventBridge tries for a day, and nobody notices. Send a sample finding, and let a critical check fail in a test account, every quarter.
- **Findings older than 90 days.** GuardDuty and Security Hub delete them, and they are not exported.
- **A silenced finding.** Whoever may work on findings in the security account can mark one as handled or lower its severity (`BatchUpdateFindings`). C-10b then stays quiet, and no alarm reports it. In other accounts an organisation rule forbids it (ADR-0014 amendment 2), and C-01b reports it, also in the management account and in accounts outside the platform's unit, which the rule does not bind.
- **A check that cannot see its resource.** Whoever controls a resource can deny AWS Config access to it. The check may then give no result or keep its last one, and C-10b stays quiet. For buckets C-05 reports the change.
- **Settings in regions we do not use.** Security Hub does not look there. GuardDuty and the trail do.
- **Bedrock's logging and data retention, and the copies of tenant keys.** AWS has no check that sees them (S-07, S-12).
- **Reading.** Who read evidence or used a key is recorded in part, and raises no alarm.

## To confirm in a test organisation

1. CloudTrail delivers into the locked bucket (`policies/log-archive/README.md`), and accepts the conditions in the trust of `psc-trail-delivery`.
2. AWS accepts every filter. Then one real call per rule, allowed and refused, raises its alarm. Above all: S3's names for changed bucket settings, `DeleteObjects`, `bedrock-mantle`,
   `ecr-public`, `oam`, `PutAlarmMuteRule`, IAM's workload identity providers, `readOnly` and `managementEvent` as true and false, and the text of a refusal by an organisation rule.
3. How late events arrive, and which time their count gets. The half hour rests on this.
4. A write to an anchor bucket from another account appears, also a refused one.
5. The names of the log streams of other accounts begin with the organisation's ID.
6. An account that joins later is recorded without further steps.
7. **Before the first real file:** whether the record of `RunTask` shows the parser's signed links. If it does, they are in this log group and in the bucket, valid for 15 minutes.
8. Whether IAM accepts a role's name in other letters, and what the record then shows. C-06 looks for both.
9. T-01 stays quiet in a small organisation at night, and fires when the trail is stopped.
10. GuardDuty: whether naming the administrator already creates its detector. If so, import it. Whether the protections can be set before the accounts join, as the module does.
11. Whether the management account is covered as a member, and how long it takes until every account is (AWS says up to 24 hours).
12. Every protection that should be off is off: in a new account, in one that had GuardDuty before, and in the management account, `AI_ANALYST` included.
13. A sample finding of high severity from the home region and from another one arrives at the on-call; one of medium severity does not. The severity compares as a number, and the forwarded event keeps its source `aws.guardduty`. **If nothing arrives at all,** suspect the condition in `findings-topic.json`: AWS lists EventBridge among the services that send
    `aws:SourceAccount` to a topic, but its own EventBridge examples show no condition. Do not just remove it; let the rule send through a role instead.
14. The parsers' tasks run with one container, also after runtime monitoring was switched on for a trial.
15. **Security Hub: the recorder appears with the plan without charge,** in every account and region we use, and checks that need it give results. Config.1 proves nothing: AWS says it always passes here. AWS's own pages contradict each other. Also whether recorded settings are charged.
16. Naming the administrator covers both halves of Security Hub, and AWS accepts the policy with that plan and with `@@none` at every level.
17. Whether the management account is checked, and an account that joins later.
18. How KMS.4 (key rotation) behaves for keys that AWS Config cannot read. If it fails for every key, it needs a decision like KMS.5.
19. A failed critical check from the home region and one from another region reach the on-call; a failed high one and a finding of GuardDuty do not. How often a failure repeats, and that marking it as handled stops it.
20. Which calls to AWS Config Security Hub makes itself, for its rules and its recorder, and what stands in `userIdentity.invokedBy`. If CloudTrail records them as `PutConfigRule`, C-01b fires on the first run, for every new account and for every check that AWS adds, and hides a real change meanwhile. Then except exactly this caller, as C-14 does for GuardDuty.
21. That Security Hub gets the plan without charge also where somebody switches it on by hand in a region we do not use.
22. Which of the critical checks fail by our own design, above all IAM.6 (hardware second factor for the root user) in accounts whose root user has no credentials.
23. Security Hub's findings: a change from a core account is refused and raises S-03, one from the management account raises C-01b, one from the security account neither. In which account CloudTrail records a change that the security account makes to a finding of another account.
24. What a check shows for a resource that denies AWS Config access: deny it on a public test bucket and read S3.2.
25. What `requestParameters.secretId` holds when a database's emergency password is read, by name, by ARN, and many at once (`BatchGetSecretValue`). AWS says that each secret gets an entry of its own. C-16 looks for `rds!`.
