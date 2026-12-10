"""AI orchestration service (LangGraph).

Holds no tenant-data DB credentials and only proposes changes (ADR-0003, ADR-0021).
"""

from psc_ai_orchestrator.telemetry import scrub_environment

# Before anything imports LangChain: no LangSmith variables, tracing off (ADR-0013 rev 3).
scrub_environment()

__version__ = "0.1.0"
