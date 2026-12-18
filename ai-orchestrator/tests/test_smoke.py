import uuid

import psc_ai_orchestrator
from psc_ai_orchestrator import ids
from psc_ai_orchestrator.graphs import GRAPHS
from psc_ai_orchestrator.runtime.runs import RunHandle, RunManager


def test_package_imports() -> None:
    assert psc_ai_orchestrator.__version__ == "0.1.0"


# ADR-0018 rev 4: run-start configuration may hold identifiers only (the full run-start path is
# covered by test_graphs.test_checkpointed_state_and_configurable_hold_identifiers_only).
def test_run_config_identifiers_only() -> None:
    spec = GRAPHS[("validation_gaps", "0.1.0")]
    handle = RunHandle(str(uuid.uuid4()), str(uuid.uuid4()), spec, str(uuid.uuid4()))
    config = RunManager._config(handle, 1)
    assert set(config) == {"configurable"}
    configurable = config["configurable"]
    # The segment is Core's segment number (an int), for the checkpoint fence (ADR-0003 am. 2).
    assert set(configurable) == {"thread_id", "assessment_version_id", "graph_version", "segment"}
    assert configurable["segment"] == 1
    assert ids.is_uuid(configurable["thread_id"]) and ids.is_uuid(configurable["assessment_version_id"])
    assert ids.VERSION.fullmatch(configurable["graph_version"])
