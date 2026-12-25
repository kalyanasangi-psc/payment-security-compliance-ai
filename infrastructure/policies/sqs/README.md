# Queue policies of the evidence pipeline (increment 1.7 I1, part 6)

Reviewed queue policies for the scan, parse and DLP queues of one cell and their dead-letter queues (ADR-0010
amendment 8, TM-65). `modules/sqs` fills the placeholders. `make infra-check` checks the templates; `make iac-check`
checks what the module makes of them.

| Queue | May send | May receive |
|---|---|---|
| `scan` | S3, for this cell's quarantine bucket only | `psc-scanner` |
| `parse` | `psc-scanner` | `psc-scanner`, which also launches the parser |
| `dlp` | `psc-scanner` | `psc-dlp-stage` |
| `scan-dead`, `parse-dead` | `psc-scanner`; SQS after three deliveries | Nobody |
| `dlp-dead` | `psc-dlp-stage`; SQS after three deliveries | Nobody |

**Why so many Deny statements.** In one account an IAM policy can allow access without the queue policy. So the Deny
statements decide who gets in, and the Allow statements repeat it. Each policy also denies:
- requests of the stages from outside the cell's SQS endpoints, and unencrypted requests;
- changing or deleting the queue, except by `psc-iac-deployer`;
- emptying the queue and starting a move of dead letters, for everybody.

The account's root user is the exception: AWS documents it as the way back in when a Deny locks everyone out. Alarm C-07 watches it.

## Rules the linter enforces (`ci-cd/scripts/sqs_policy_lint.py`)

- Each policy has exactly the statements the linter builds from the table above. A missing, changed or extra one fails.
- The table is fixed in the linter's code. `manifest.json` repeats it and must agree.
- The policies stay within AWS's quotas: 8,192 bytes, 20 statements, 7 actions per statement, 10 conditions.

## What the queue code in the evidence service must do (1.5c-2)

Built in `pipeline/aws_sqs.py` (ADR-0010 amendment 11). Tested against an emulator that does not enforce these policies.

- **Scan queue:** read the S3 event, ignore S3's test event, and take the upload from the object key (which S3
  URL-encodes). Refuse an event that names another bucket.
- **While working:** extend the time the message stays hidden. SQS allows 12 hours in total. The code stops after
  one hour (parse: two).
- **When sending to parse and DLP:** set the tenant as message group. It comes from the checked object key.
- **When giving up:** send the message with its reason to the stage's own dead-letter queue, then delete the original.
  At the scan stage send only the upload id, object key and reason, not S3's event. Of a
  message that cannot be read, send only the reason.
- **Never log S3's event.** It holds the uploader's IP address.
- **Duplicates:** SQS may deliver any message twice, and S3 may send an event twice. The stages handle this (ADR-0010
  amendment 9), except two runs of one stage at the same time, which the hidden time must prevent.
- Take the queue URLs from configuration, so that no right to look them up is needed.

## Not covered

- **The scanner role holds both ends of the parse queue,** so it could skip the scan. It could also report a false
  scan result to Core, so the queue adds nothing to what a compromised scanner can do (TM-07). A separate role for
  the parser launcher is to be decided with the `parser` module; it would also change the bucket and key policies.
- **Dead letters.** Nobody can read or replay them, and they disappear after 14 days. An operator procedure and role
  need approval first (ALARMS G-01).
- **Personal data in the scan queue.** S3's event names the uploader's IP address. An event that SQS itself moves to
  `scan-dead` stays there up to 14 days, and nobody can delete it.
- **Cutting the feed.** Whoever may change the quarantine bucket's notifications can stop uploads from being scanned. No
  bucket policy denies this; IAM limits it and alarm C-05 reports it.
- **The roles themselves.** The policies trust role names; alarm C-06 watches the roles. C-13 watches the queues.

## Not verified yet (needs the AWS dev account)

- **First:** AWS accepts the policies. Its least-privilege guide denies the same four administration actions to others,
  but not `PurgeQueue` or `StartMessageMoveTask`. If AWS refuses an action, the queue is not created. Deny that
  action with an SCP or permissions boundary instead, before the pipeline is used.
- IAM Access Analyzer finds nothing, and a new queue has its policy from the first moment.
- S3 can deliver to a queue encrypted with SQS's own keys. AWS documents the setup for customer keys only.
- S3's requests carry `aws:SourceArn` and pass the Deny statements.
- SQS can still move failed messages to a dead-letter queue whose policy refuses every other sender. If it cannot, a
  poison message is delivered until it expires after four days.
- The stages' requests carry the role ARN and `aws:SourceVpce`.
- `psc-iac-deployer` can still change a queue policy after the first apply. If its role is lost, create it again under
  the same name, or use the root user.
