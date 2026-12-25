"""The sweeper: deletes what stuck uploads leave behind (ADR-0010 amendment 10, FR-ING-09).

Core fails an upload that has no outcome 12 hours after its creation, and hands every finished upload
to the sweeper after 13 hours. The sweeper deletes the original and every name parser output can have,
and only then reports the upload as cleaned. It needs no right but to delete in the quarantine and
intermediate buckets: it cannot read or list them, so it never learns whether an object was there.

An upload that is not reported comes back from Core after 10 minutes, and Core raises the alarm if
that goes on (ALARMS D-13). Run it as a scheduled job, more than once an hour.
"""

from __future__ import annotations

import logging
from dataclasses import dataclass

from psc_evidence.pipeline.ports import (
    CoreCleanups,
    DueUpload,
    IntakeRefusedError,
    IntakeUnavailableError,
    InvalidKeyError,
    ObjectStore,
)
from psc_evidence.pipeline.stages import best_effort, transient_keys

_LOG = logging.getLogger(__name__)

# Small, because a claimed batch is always worked through: Core counts all of it as tried.
BATCH = 10
MAX_BATCHES = 200


@dataclass(frozen=True, slots=True)
class SweepResult:
    cleaned: int
    failed: int


def sweep(quarantine: ObjectStore, intermediate: ObjectStore, core: CoreCleanups) -> SweepResult:
    """One bounded run. Every failure is logged as an alert; none stops the other uploads."""
    cleaned = failed = 0
    for _ in range(MAX_BATCHES):
        try:
            due = core.due(BATCH)
        except (IntakeUnavailableError, IntakeRefusedError) as e:
            _LOG.error("ALERT sweep: Core gave no work (%s)", type(e).__name__)
            return SweepResult(cleaned, failed + 1)
        if not due:
            break
        done = 0
        for upload in due:
            reason = _clean(quarantine, intermediate, core, upload)
            if reason is None:
                done += 1
            else:
                _LOG.error("ALERT sweep: upload %s not cleaned: %s", upload.upload_id, reason)
        cleaned += done
        failed += len(due) - done
        if done == 0:
            # Probably storage or Core is down. If it is these uploads, the next run starts with
            # others: Core hands out the longest untried first.
            _LOG.error("ALERT sweep: ended, a whole batch of %d failed", len(due))
            break
    _LOG.info("sweep: %d uploads cleaned, %d failed", cleaned, failed)
    return SweepResult(cleaned, failed)


def _clean(
    quarantine: ObjectStore, intermediate: ObjectStore, core: CoreCleanups, upload: DueUpload
) -> str | None:
    """Deletes one upload's objects and reports it; the reason (a machine code) if that failed."""
    try:
        original, outputs = transient_keys(upload.upload_id, upload.object_key)
    except (InvalidKeyError, ValueError):
        return "invalid_key"  # nothing is deleted on the strength of a key that is not this upload's
    try:
        # Try them all, even after a failure: the next run then has less left to do.
        done = [_deleted(quarantine, original)] + [_deleted(intermediate, key) for key in outputs]
        if not all(done):
            return "delete_failed"
        core.cleaned(upload.upload_id)
    except IntakeUnavailableError:
        return "core_unavailable"
    except IntakeRefusedError as e:
        return f"refused_{e.code.lower()}"
    except Exception as e:  # noqa: BLE001 - one upload must not stop the others; never log content
        return f"error_{type(e).__name__}"
    return None


def _deleted(store: ObjectStore, key: str) -> bool:
    try:
        return best_effort(lambda: store.delete(key))
    except Exception as e:  # noqa: BLE001 - an unexpected storage error must not spare the other keys
        _LOG.error("sweep: unexpected storage error %s", type(e).__name__)
        return False
