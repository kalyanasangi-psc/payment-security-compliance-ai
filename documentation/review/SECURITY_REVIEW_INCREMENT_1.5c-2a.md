# Security review — increment 1.5c-2 (local): PDF, Office and OCR parsing; runtime dispatch

| Item | Value |
|---|---|
| Date | 2026-12-10 |
| Scope | `evidence-collection/src/psc_evidence/pipeline/` (`pdf.py`, `ooxml.py`, `ocr.py`, `images.py`, `workfiles.py`, `parser.py`, `limits.py`, `stages.py`), gate #28 corpus, CI Tesseract install; Core agent-run dispatch (`AgentRunService`, `AgentRunController`) and `SessionFlowTest` |
| Reviewer | Independent `security-reviewer` subagents (read-only): parsing review and re-review; runtime dispatch review (in its session) |
| Decisions | ADR-0010 amendment 4; evaluation `review/EVALUATION_PARSING_OCR.md` |

## Parsing — review: nothing blocking leakage; 3 medium, 8 low

Confirmed adequate: every pypdf decode path (content, object and xref streams, attachments, XFA, XMP) goes through the counted decoder; JBIG2 off; every OOXML XML part through the hardened parser; relationship targets never resolved; shared embedding budgets; OCR fed the exact bytes that were checked.

| # | Finding | Resolution |
|---|---|---|
| M1 | A hostile parser child could plant a FIFO, device, hard link or symlinked directory in its work folder and hang or redirect the parent | Work folder opened by descriptor before the child starts; files opened through it with `O_NOFOLLOW`/`O_NONBLOCK`, regular, ours, one link, size-capped, bounded reads; gate items for each attack |
| M2 | Values cut at 4,096 characters could split a PAN into a fragment DLP misses | Cut back to a letter boundary, dropping any trailing run of digits and punctuation, then `[truncated]` |
| M3 | Content skipped with no refusal or flag (images on text pages, inline and appearance images, EMF/WMF/GIF/SVG, non-XML OOXML parts, attribute-held text, sheets at other paths) | `coverage:unread` unit lists every unread item; parts classified by content type; SVG read as XML; attribute text extracted; gate items for screenshot-on-text-page, EMF and SVG |
| L1–L8 | Import after fork; `RLIMIT_NPROC` for root and no `RLIMIT_AS` on macOS; Tesseract error detection; unbounded OCR output; decoding after budget; unpinned OCR libraries in CI; weak accepted-item check; OLE refusal by path | Module-level import; documented; `(?i)\berror\b` tested against 5.5.5; capped incremental reads; early stop; `libtesseract5` and `liblept5` pinned and checked with `dpkg-query`; no 13–19 digit run allowed in accepted items; OLE refused by signature, content type or relationship type |

## Parsing — re-review: nothing blocking; 1 medium, 5 low (all fixed)

| # | Finding | Resolution |
|---|---|---|
| N1 | SVG image and link `href`s dropped silently | External links listed with external relationships; `data:` URIs listed in coverage by media type only; gate item |
| N2 | The child still received its work folder as a path | Work root 0700, owner and mode checked; folders created, used and removed through descriptors; child moved in by `fchdir`, relative output path |
| N3 | Truncation kept digits when the cut fell on `_`, `,`, `:` or a Unicode dash | Whole trailing run of non-letters dropped; tests per separator |
| N4 | Any part named `.rels` treated as relationships | Only `_rels/*.rels` with the relationships content type |
| N5 | Process group could be signalled after the process was reaped | Group killed before waiting; never signalled after reaping |
| N6 | Shared strings copied per cell | Cleaned once, referenced, resolved bytes counted against a 256 MiB budget (`archive_too_large`) |

## Runtime dispatch — review: no high or medium

Fixed: the follow-up cancel was skipped when recording the failure itself failed (L1); the outcome was unrecorded and the 503 message misleading (L2); stale javadoc (L4); a pending runtime call can run only once (I2). Open (recorded): a late start can reach the AI service after its own cancel (needs an AI-side contract change; harmless today, since Core refuses tool calls on a run that is not running); no job ends runs still marked running after their segment deadline; `agent_run` status writes bypass the transition service (from 1.6a).

## Verification

- Gate #28: 84 items, all stopped or neutralised as expected (15 accepted in neutralised form), 32 reasons, Tesseract 5.5.5.
- Negative checks (reverted): external-relationship listing removed → template-injection item fails; first sheet only → hidden-sheet PAN item fails; pixel checks removed → both image bombs change reason and the gate fails.
- New Core test: the runtime is called with no transaction active and no pooled connection held, for start, resume, cancel and a failing start.

## Residuals

Listed-but-unread content is a DLP coverage gap; a PAN split across two units is not detected; `RLIMIT_AS` is not enforced on macOS and `RLIMIT_NPROC` not for root (Linux task from 1.5c-2 AWS); parser process isolation remains the local runner until the Fargate task; `SessionFlowTest.uninvitedUserIsDenied` cause unconfirmed (diagnostics added).
