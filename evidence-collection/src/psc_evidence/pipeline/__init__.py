"""Evidence pipeline: quarantine -> scan -> parse (sandboxed) -> DLP -> Core intake (ADR-0010).

Increment 1.5c-1 runs every stage locally behind ports (:mod:`.ports`). This package must stay
light: the sandboxed parser child imports it.
"""
