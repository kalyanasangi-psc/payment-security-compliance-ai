"""Bedrock Converse adapter: written against the typed interface, **disabled** until B-03.

B-03 (model provider, geography and inference profile approval) is open and ``boto3`` is not a
dependency of this service. The adapter refuses to be constructed unless explicitly enabled, and the
server refuses a configuration that selects it (see ``runtime.config``). When B-03 clears, enabling it
needs: the approval record, ``boto3`` pinned and licence-checked, the VPC endpoint, the tenant model
policy (ADR-0024) and Bedrock invocation logging kept off (LLD §5.4).
"""

from __future__ import annotations

import importlib
from typing import Any

from psc_ai_orchestrator.gateway.types import AdapterRequest, AdapterResponse, AdapterUnavailableError

CONNECT_TIMEOUT_SECONDS = 5
READ_TIMEOUT_SECONDS = 60
_THROTTLING = frozenset({"ThrottlingException", "ServiceUnavailableException", "ModelTimeoutException"})


class BedrockDisabledError(RuntimeError):
    pass


class BedrockConverse:
    def __init__(self, model_id: str, region: str, *, enabled: bool = False, client: Any = None) -> None:
        if not enabled:
            raise BedrockDisabledError("the Bedrock adapter is disabled until B-03 is approved")
        self._model_id = model_id
        if client is None:
            boto3: Any = importlib.import_module("boto3")
            botocore_config: Any = importlib.import_module("botocore.config")
            # Every model call has a deadline (ADR-0003 amendment 2): a stopped execution waits at
            # most this long before it sees its stop flag.
            client = boto3.client(
                "bedrock-runtime",
                region_name=region,
                config=botocore_config.Config(
                    connect_timeout=CONNECT_TIMEOUT_SECONDS,
                    read_timeout=READ_TIMEOUT_SECONDS,
                    retries={"max_attempts": 1},
                ),
            )
        self._client = client

    @property
    def model_id(self) -> str:
        return self._model_id

    def cost_micros(self, input_tokens: int, output_tokens: int) -> int:
        raise BedrockDisabledError("Bedrock prices come with its approval (B-03)")

    @staticmethod
    def converse_request(model_id: str, request: AdapterRequest) -> dict[str, Any]:
        """The Converse API request: the system prompt alone in ``system``; data only in messages."""
        return {
            "modelId": model_id,
            "system": [{"text": request.system}],
            "messages": [{"role": m.role, "content": [{"text": m.text}]} for m in request.messages],
            "inferenceConfig": {"maxTokens": request.max_tokens},
        }

    def invoke(self, request: AdapterRequest) -> AdapterResponse:
        try:
            answer: Any = self._client.converse(**self.converse_request(self._model_id, request))
        except Exception as e:
            code = getattr(e, "response", {}).get("Error", {}).get("Code", "")
            if code in _THROTTLING:
                raise AdapterUnavailableError(code) from None
            raise
        blocks = answer["output"]["message"]["content"]
        text = "".join(b.get("text", "") for b in blocks if isinstance(b, dict))
        usage = answer.get("usage", {})
        return AdapterResponse(
            text=text,
            input_tokens=int(usage.get("inputTokens", 0)),
            output_tokens=int(usage.get("outputTokens", 0)),
            model_version=self._model_id,
        )
