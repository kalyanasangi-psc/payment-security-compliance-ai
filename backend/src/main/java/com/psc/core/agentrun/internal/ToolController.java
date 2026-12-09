package com.psc.core.agentrun.internal;

import com.psc.core.identityaccess.OboCall;
import com.psc.core.shared.security.AgentToolAuthz;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The internal agent tool endpoint (INTERNAL_TOOL_CONTRACTS.md): one operation per tool name,
 * served only on the internal tool listener. The {@link OboCall} comes from the verified token,
 * never from the request; the body is read raw so that it is parsed strictly by the dispatcher.
 */
@RestController
@RequestMapping("/internal/tools")
class ToolController {

  private final ToolDispatcher dispatcher;

  ToolController(ToolDispatcher dispatcher) {
    this.dispatcher = dispatcher;
  }

  @PostMapping("/{name}")
  @AgentToolAuthz(ToolDispatcher.ACTION)
  public ResponseEntity<Object> callTool(
      @PathVariable String name,
      OboCall call,
      @RequestHeader(value = "Idempotency-Key", required = false) String key,
      @RequestBody(required = false) byte[] body) {
    return dispatcher.dispatch(name, call, key, body);
  }
}
