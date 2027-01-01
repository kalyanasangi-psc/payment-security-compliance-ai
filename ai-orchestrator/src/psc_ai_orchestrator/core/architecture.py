"""The kinds of the approved architecture model (ADR-0019), as in customer-architecture.schema.json."""

from typing import Literal

ElementType = Literal[
    "business_function",
    "payment_function",
    "application",
    "service",
    "api",
    "database",
    "mobile_application",
    "sdk",
    "cloud_resource",
    "network_component",
    "hsm",
    "secure_element",
    "cryptographic_component",
    "external_system",
    "third_party_service_provider",
    "deployment_environment",
]
ConnectionType = Literal[
    "depends_on",
    "communicates_with",
    "authenticates_to",
    "cryptographic_dependency",
    "security_impacting",
    "hosted_on",
    "managed_by",
]
FlowKind = Literal["payment", "sensitive"]
DataType = Literal[
    "pan",
    "truncated_pan",
    "sad",
    "pin_block",
    "cryptographic_key",
    "token",
    "personal_data",
    "credentials",
    "other",
]
