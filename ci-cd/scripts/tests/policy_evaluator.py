"""A small evaluator of AWS policies for the decision tables in the tests. Ours, not AWS's.

It knows only what our policies use, and raises an error for anything else.
"""

from __future__ import annotations

from fnmatch import fnmatchcase
from typing import Any

MEMBERS = {"Sid", "Effect", "Principal", "Action", "NotAction", "Resource", "NotResource", "Condition"}


def as_list(value: Any) -> list[Any]:
    return value if isinstance(value, list) else [value]


def arn_like(value: str, pattern: str) -> bool:
    """AWS compares the six parts of an ARN one by one, so a star does not reach across a colon."""
    parts, patterns = value.split(":", 5), pattern.split(":", 5)
    return len(parts) == len(patterns) and all(fnmatchcase(a, b) for a, b in zip(parts, patterns, strict=True))


def holds(operator: str, actual: Any, wanted: list[str]) -> bool:
    """One condition. A missing key fails a positive comparison and satisfies a negated one."""
    equal = {"StringEquals": str.__eq__, "ArnEquals": arn_like, "ArnLike": arn_like}
    if operator == "Null":
        return (actual is None) == (wanted == ["true"])
    if operator == "Bool":
        return actual is not None and actual in wanted
    if operator == "NumericLessThan":
        return actual is not None and float(actual) < float(wanted[0])
    if operator == "ForAnyValue:StringEquals":
        return any(value in wanted for value in actual or [])
    if operator.endswith("IfExists"):
        return actual is None or holds(operator.removesuffix("IfExists"), actual, wanted)
    positive = operator.replace("Not", "")
    if positive not in equal:
        raise ValueError(f"the evaluator does not know {operator}")
    found = actual is not None and any(equal[positive](actual, value) for value in wanted)
    return found != ("Not" in operator)


def resolved(value: str, keys: dict[str, Any]) -> str:
    """Fills the one variable of AWS's that the rules use, and refuses any other."""
    value = value.replace("${aws:PrincipalAccount}", keys["aws:PrincipalAccount"])
    if "${" in value:
        raise ValueError(f"the evaluator does not know {value}")
    return value


def matches(statement: dict[str, Any], who: str, action: str, resource: str, keys: dict[str, Any]) -> bool:
    """Whether the statement speaks about this call. who is an ARN or the name of an AWS service."""
    if set(statement) - MEMBERS or statement["Effect"] not in ("Allow", "Deny"):
        raise ValueError("the evaluator does not know this statement")
    if ("Action" in statement) == ("NotAction" in statement) or ("Resource" in statement) == ("NotResource" in statement):
        raise ValueError("a statement has one kind of action and one kind of resource")
    principal = statement.get("Principal", "*")
    if principal != "*":
        if set(principal) - {"AWS", "Service"}:
            raise ValueError(f"the evaluator does not know {principal}")
        if who not in [name for names in principal.values() for name in as_list(names)]:
            return False
    named = any(fnmatchcase(action.lower(), a.lower()) for a in as_list(statement.get("Action", statement.get("NotAction"))))
    placed = any(r == "*" or fnmatchcase(resource, r) for r in as_list(statement.get("Resource", statement.get("NotResource"))))
    return (
        named == ("Action" in statement)
        and placed == ("Resource" in statement)
        and all(
            holds(operator, keys.get(key), [resolved(value, keys) for value in as_list(wanted)])
            for operator, body in statement.get("Condition", {}).items()
            for key, wanted in body.items()
        )
    )
