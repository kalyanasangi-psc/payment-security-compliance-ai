package com.psc.core.shared.persistence;

import com.psc.core.shared.security.TenantContextHolder;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The only way application code reaches the database. Refuses to run outside a transaction, and
 * refuses statements when the bound tenant differs from the tenant the transaction started with (a
 * context switched inside an open transaction would otherwise run against the old tenant).
 */
@Component
public class TenantJdbc {

  private final JdbcClient jdbc;
  private final TenantAwareTransactionManager transactions;

  public TenantJdbc(JdbcClient jdbc, TenantAwareTransactionManager transactions) {
    this.jdbc = jdbc;
    this.transactions = transactions;
  }

  public JdbcClient.StatementSpec sql(String sql) {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("database access requires a transaction");
    }
    String bound = TenantContextHolder.current().map(c -> c.tenantId().toString()).orElse("");
    Optional<String> atBegin = transactions.tenantOfCurrentTransaction();
    if (atBegin.isEmpty() || !atBegin.get().equals(bound)) {
      throw new IllegalStateException("tenant context changed inside a transaction");
    }
    return jdbc.sql(sql);
  }
}
