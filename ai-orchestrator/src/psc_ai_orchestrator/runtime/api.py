"""The runtime API Core calls (INTERNAL_TOOL_CONTRACTS.md §5; LLD §5.1).

``POST /internal/runs``, ``POST /internal/runs/{threadId}/resume``, ``POST /internal/runs/{threadId}/cancel``,
``POST /internal/runs/{threadId}/stop`` (ADR-0003 amendment 2: stop a lost segment, keep the thread)
(and ``GET /internal/runs/{threadId}`` for status, identifiers only). Only Core reaches it: the server
requires a client certificate issued directly by the internal CA with Core's exact subject (checked
in :mod:`server` before any HTTP is read). Bodies are strict JSON of bounded size with exactly the
contract's members; answers are ``application/json`` ``{"threadId", "status"}`` or problem+json with a
stable ``code``. The token is never echoed, logged or put in an error.
"""

from __future__ import annotations

from typing import Any

from starlette.applications import Starlette
from starlette.concurrency import run_in_threadpool
from starlette.requests import Request
from starlette.responses import JSONResponse, Response
from starlette.routing import Route

from psc_ai_orchestrator import ids, jsonutil
from psc_ai_orchestrator.runtime.runs import CancelledThread, RunHandle, RunManager, RunRefusedError

MAX_BODY = 16 * 1024
_START = {"threadId", "graph", "graphVersion", "assessmentVersionId", "input", "token"}
_RESUME = {"decision", "token"}


def problem(status: int, code: str) -> Response:
    return JSONResponse(
        {"type": "about:blank", "title": code.replace("_", " ").capitalize(), "status": status, "code": code},
        status_code=status,
        media_type="application/problem+json",
    )


def accepted(handle: RunHandle | CancelledThread) -> Response:
    return JSONResponse({"threadId": handle.thread_id, "status": handle.status}, status_code=202)


async def _body(request: Request) -> Any:
    if request.headers.get("content-type", "").split(";")[0].strip().lower() != "application/json":
        raise RunRefusedError(415, "UNSUPPORTED_MEDIA_TYPE")
    length = request.headers.get("content-length")
    if length is None or not length.isdigit():
        raise RunRefusedError(411, "LENGTH_REQUIRED")
    if int(length) > MAX_BODY:
        raise RunRefusedError(413, "PAYLOAD_TOO_LARGE")
    raw = b""
    async for chunk in request.stream():
        raw += chunk
        if len(raw) > MAX_BODY:
            raise RunRefusedError(413, "PAYLOAD_TOO_LARGE")
    try:
        return jsonutil.loads(raw)
    except jsonutil.StrictJsonError:
        raise RunRefusedError(400, "INVALID_JSON") from None


def _string_map(value: object) -> dict[str, str]:
    if not isinstance(value, dict) or not all(
        isinstance(k, str) and isinstance(v, str) for k, v in value.items()
    ):
        raise RunRefusedError(400, "INVALID_REQUEST")
    return dict(value)


def _thread(request: Request) -> str:
    thread_id = str(request.path_params["thread_id"])
    if not ids.is_uuid(thread_id):
        raise RunRefusedError(404, "RUN_NOT_FOUND")
    return thread_id


def build_app(manager: RunManager, *, lifespan: Any = None) -> Starlette:
    async def start(request: Request) -> Response:
        try:
            body = await _body(request)
            if not isinstance(body, dict) or set(body) != _START:
                raise RunRefusedError(400, "INVALID_REQUEST")
            thread_id, graph, version, avid, token = (
                body["threadId"],
                body["graph"],
                body["graphVersion"],
                body["assessmentVersionId"],
                body["token"],
            )
            if not (ids.is_uuid(thread_id) and ids.is_uuid(avid) and isinstance(token, str)):
                raise RunRefusedError(400, "INVALID_REQUEST")
            if not (isinstance(graph, str) and ids.GRAPH.fullmatch(graph)):
                raise RunRefusedError(400, "INVALID_REQUEST")
            if not (isinstance(version, str) and ids.VERSION.fullmatch(version)):
                raise RunRefusedError(400, "INVALID_REQUEST")
            run_input = _string_map(body["input"])
            handle = await run_in_threadpool(manager.start, thread_id, graph, version, avid, run_input, token)
        except RunRefusedError as e:
            return problem(e.status, e.code)
        except ValueError:
            return problem(400, "INVALID_REQUEST")
        return accepted(handle)

    async def resume(request: Request) -> Response:
        try:
            thread_id = _thread(request)
            body = await _body(request)
            if not isinstance(body, dict) or set(body) != _RESUME or not isinstance(body["token"], str):
                raise RunRefusedError(400, "INVALID_REQUEST")
            handle = await run_in_threadpool(manager.resume, thread_id, body["decision"], body["token"])
        except RunRefusedError as e:
            return problem(e.status, e.code)
        except ValueError:
            return problem(400, "INVALID_REQUEST")
        return accepted(handle)

    async def cancel(request: Request) -> Response:
        try:
            thread_id = _thread(request)
            body = await _body(request)
            if body != {}:
                raise RunRefusedError(400, "INVALID_REQUEST")
            handle = await run_in_threadpool(manager.cancel, thread_id)
        except RunRefusedError as e:
            return problem(e.status, e.code)
        return accepted(handle)

    async def stop(request: Request) -> Response:
        # Core's stop of a lost segment (ADR-0003 amendment 2): 202 once that segment's execution
        # has returned here (or none runs here), 409 STOPPING while it still runs; the thread stays
        # open and resumable either way.
        try:
            thread_id = _thread(request)
            body = await _body(request)
            segment = body.get("segment") if isinstance(body, dict) else None
            if (
                not isinstance(body, dict)
                or set(body) != {"segment"}
                or not isinstance(segment, int)
                or isinstance(segment, bool)
                or not 1 <= segment <= 1_000_000
            ):
                raise RunRefusedError(400, "INVALID_REQUEST")
            confirmed = await run_in_threadpool(manager.stop, thread_id, segment)
        except RunRefusedError as e:
            return problem(e.status, e.code)
        if not confirmed:
            return problem(409, "STOPPING")
        return JSONResponse({"threadId": thread_id, "status": "stopped"}, status_code=202)

    async def status(request: Request) -> Response:
        try:
            thread_id = _thread(request)
        except RunRefusedError as e:
            return problem(e.status, e.code)
        handle = manager.get(thread_id)
        if handle is None:
            return problem(404, "RUN_NOT_FOUND")
        return JSONResponse(
            {
                "threadId": handle.thread_id,
                "status": handle.status,
                "code": handle.last_code,
                "segments": handle.segments,
            }
        )

    return Starlette(
        routes=[
            Route("/internal/runs", start, methods=["POST"]),
            Route("/internal/runs/{thread_id}/resume", resume, methods=["POST"]),
            Route("/internal/runs/{thread_id}/cancel", cancel, methods=["POST"]),
            Route("/internal/runs/{thread_id}/stop", stop, methods=["POST"]),
            Route("/internal/runs/{thread_id}", status, methods=["GET"]),
        ],
        lifespan=lifespan,
    )
