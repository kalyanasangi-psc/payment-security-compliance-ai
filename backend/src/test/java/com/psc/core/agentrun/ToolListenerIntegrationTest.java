package com.psc.core.agentrun;

import static com.psc.core.agentrun.AgentToolSupport.AI_SUBJECT;
import static com.psc.core.agentrun.AgentToolSupport.STORES;

import com.psc.core.support.IntegrationTest;
import com.psc.core.support.TestCa;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Base of the agent tool tests: the tool listener enabled with a CA generated at run time. */
abstract class ToolListenerIntegrationTest extends IntegrationTest {

  @DynamicPropertySource
  static void tools(DynamicPropertyRegistry registry) {
    registry.add("psc.tools.port", () -> "0");
    registry.add("psc.tools.trust-store", () -> STORES.resolve("trust.p12").toString());
    registry.add("psc.tools.trust-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.tools.key-store", () -> STORES.resolve("server.p12").toString());
    registry.add("psc.tools.key-store-password", () -> TestCa.STORE_PASSWORD);
    registry.add("psc.tools.subject", () -> AI_SUBJECT);
    registry.add("psc.tools.crl", () -> STORES.resolve("tools.crl").toString());
  }
}
