# Alarms on the organisation's CloudTrail record

What raises an alarm, and the policies of the trail (ADR-0013 amendment 2). `modules/org-trail` turns each rule of `alarms.json` into a filter on the trail's log group
in the management account. `make infra-check` checks the files; `make iac-check` checks what the module makes of them. What to do on an alarm is in `documentation/operations/ALARMS.md`.

| File | What |
|---|---|
| `alarms.json` | The alarms by their IDs in ALARMS.md, with their rules. Its first lines explain the members of a rule |
| `trail-role-trust.json`, `trail-role-permissions.json` | `psc-trail-delivery`: CloudTrail takes it, for our trail only, and writes to that log group only |
| `topic.json` | Only this account's `psc-trail-` alarms may send to the topic |
| `manifest.json` | Placeholders; the regions where the trail may live; calls that no alarm sees, with the reason |

- **Refused attempts count too.** AWS often leaves out the details of a refused call, such as the name of the role. So C-06 also fires on every
  refused IAM change without a role's name. For `AssumeRole` (C-07) and files under `restores/` (D-09) that would be constant noise: there a refused attempt may go unseen, unless S-03 reports it.
- **An exception is exact:** one role name or one call, never a pattern. It holds for roles only: a user of that name is not excepted.
  A role of the same name in another account would be excepted as well; creating it raises C-06.
- **Approved changes raise alarms too.** They are compared with the change by hand.
- **To add an alarm:** its row in ALARMS.md, its rules here, a sample event in `tests/test_detection_policy_lint.py`.

## Rules the linter enforces (`ci-cd/scripts/detection_policy_lint.py`)

- Every call that an organisation rule guards, the tenant-key guard included, and every call that an alarm's row in ALARMS.md names, is seen by a rule or stands in `notCovered` with a reason.
- A filter has at most 1,024 characters. There are at most 100 filters, five of them with a regular expression, two in one filter. These are AWS's limits.
- The three policies are exactly the ones the linter holds.
- No alarm may disappear, and a rule with a condition does not count as cover for a guarded call.
- The tests send sample events through the text of every filter. The events follow AWS's documentation and the evaluator is ours, so neither shows what AWS really does.

## Not covered

- **Events over 256 KB.** CloudTrail does not send them to a log group. They are in the bucket.
- **Speed.** CloudTrail delivers after about five minutes on average, without a guarantee. An event that arrives more than half an hour late may raise no alarm.
- **A second event while an alarm is on** sends no message. An alarm stays on for up to half an hour after its last event.
- **The management account itself.** Whoever controls it can switch off the trail and the alarms. The attempt raises C-01, if the message still gets out.
- **Delivery into the bucket.** T-01 watches the log group only.
- **The security group of a running network interface** (`ModifyNetworkInterfaceAttribute`). The cluster's network changes it all the time.
- **Object calls on a bucket that nobody named to the module.** Its output `watched_buckets` lists the ones it watches.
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
