package com.psc.core.shared.persistence;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psc.core.shared.security.TenantContextHolder;
import com.psc.core.support.IntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/** Statements are refused outside a transaction or after the tenant changed inside one. */
class TenantJdbcGuardTest extends IntegrationTest {

  @Autowired private TenantJdbc jdbc;
  @Autowired private TransactionTemplate transactions;

  @Test
  void refusesOutsideATransaction() {
    assertThatThrownBy(() -> jdbc.sql("SELECT 1")).hasMessageContaining("requires a transaction");
  }

  @Test
  void refusesWhenTheTenantChangesInsideATransaction() {
    assertThatThrownBy(() ->
            TenantContextHolder.callInTenant(
                UUID.randomUUID(),
                () ->
                    transactions.execute(s ->
                        TenantContextHolder.callInTenant(
                            UUID.randomUUID(),
                            () -> jdbc.sql("SELECT 1").query(Integer.class).single()))))
        .hasMessageContaining("tenant context changed");
  }
}
