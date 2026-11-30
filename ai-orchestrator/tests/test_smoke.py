import psc_ai_orchestrator


def test_package_imports() -> None:
    assert psc_ai_orchestrator.__version__ == "0.1.0"


# ADR-0018 rev 4: run-start configuration may hold identifiers only. The run-start code
# arrives in increment 1.6; this placeholder records the pending test instead of faking it.
def test_run_config_identifiers_only_pending() -> None:
    import pytest

    pytest.skip("Pending increment 1.6: assert configurable/metadata contain identifiers only")
