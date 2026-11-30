---
name: rtm-update
description: Regenerate the requirement traceability matrix and check coverage.
---

1. `python3 -I tools/requirements/build_rtm.py documentation/requirements/REQUIREMENT_INVENTORY.csv > documentation/requirements/REQUIREMENT_TRACEABILITY_MATRIX.csv`
2. Confirm every inventory id appears once and no cell is empty.
3. Update REQUIREMENT_TRACEABILITY_MATRIX.md counts.
