package com.psc.core.agentrun;

import static org.assertj.core.api.Assertions.assertThat;

import com.psc.core.agentrun.AgentToolSupport.StartedRun;
import com.psc.core.agentrun.AgentToolSupport.ToolClient;
import com.psc.core.agentrun.internal.RecordingAgentRuntime;
import com.psc.core.identityaccess.internal.listener.ToolListener;
import com.psc.core.support.AssessmentWorld;
import com.psc.core.support.Json;
import com.psc.core.support.Passkey;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/** Tool calls of a run, for tests outside this package. */
public abstract class SearchTools extends ToolListenerIntegrationTest {

  @Autowired private ToolListener toolListener;
  @Autowired private RecordingAgentRuntime agentRuntime;

  /** A started run and its tools. */
  protected final class Agent {

    private final AssessmentWorld world;
    private final String assessment;
    private final StartedRun run;
    private final ToolClient client;

    private Agent(AssessmentWorld world, String assessment, String graph) {
      this.world = world;
      this.assessment = assessment;
      agentRuntime.bindCertificate(AgentToolSupport.thumbprint(AgentToolSupport.AI));
      this.client = new ToolClient(AgentToolSupport.AI, toolListener.port());
      this.run = AgentToolSupport.start(agentRuntime, world.manager, assessment, graph, null);
    }

    public HttpResponse<String> call(String tool, Map<String, Object> input) {
      return client.call(
          tool,
          run.token(),
          run.threadId(),
          UUID.randomUUID().toString(),
          Passkey.json().writeValueAsString(input));
    }

    private JsonNode envelope(String tool, Map<String, Object> input) {
      HttpResponse<String> response = call(tool, input);
      assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
      JsonNode body = Json.read(response.body());
      AgentToolSupport.assertOutput(tool, body.path("data"));
      return body;
    }

    public JsonNode data(String tool, Map<String, Object> input) {
      return envelope(tool, input).path("data");
    }

    public String trust(String tool, Map<String, Object> input) {
      return envelope(tool, input).path("trust").asString();
    }

    public void end() {
      AgentToolSupport.cancelIfActive(world.manager, assessment, run.runId());
    }
  }

  protected Agent agent(AssessmentWorld world, String assessment, String graph) {
    return new Agent(world, assessment, graph);
  }
}
