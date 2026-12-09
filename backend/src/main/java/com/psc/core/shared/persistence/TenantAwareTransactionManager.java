package com.psc.core.shared.persistence;

import com.psc.core.shared.security.TenantContext;
import com.psc.core.shared.security.TenantContextHolder;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Copies the request's tenant and user into the database transaction (ADR-0008, ADR-0021).
 *
 * <p>Every transaction starts with {@code set_config('app.tenant_id', ?, true)} and {@code
 * set_config('app.user_id', ?, true)}: the bound ids, or empty strings when no context is bound.
 * The settings are transaction-local, so pooled connections never carry them into another
 * transaction. Row-level security policies treat empty values as "no rows" (fail closed). This is
 * the only place that sets them. The tenant used at begin is remembered per transaction so that
 * {@link TenantJdbc} can refuse statements issued under a different bound tenant.
 */
public class TenantAwareTransactionManager extends DataSourceTransactionManager {

  private static final long serialVersionUID = 1L;
  private static final String NONE = "";

  private final transient Map<ConnectionHolder, String> tenantAtBegin =
      Collections.synchronizedMap(new WeakHashMap<>());
  private final transient ThreadLocal<String> pending = new ThreadLocal<>();

  public TenantAwareTransactionManager(DataSource dataSource) {
    super(dataSource);
  }

  @Override
  protected void prepareTransactionalConnection(Connection con, TransactionDefinition definition)
      throws SQLException {
    super.prepareTransactionalConnection(con, definition);
    Optional<TenantContext> context = TenantContextHolder.current();
    String tenant = context.map(c -> c.tenantId().toString()).orElse(NONE);
    String user = context.flatMap(TenantContext::userId).map(Object::toString).orElse(NONE);
    try (PreparedStatement statement =
        con.prepareStatement(
            "SELECT set_config('app.tenant_id', ?, true), set_config('app.user_id', ?, true)")) {
      statement.setString(1, tenant);
      statement.setString(2, user);
      statement.execute();
    }
    pending.set(tenant);
  }

  @Override
  protected void doBegin(Object transaction, TransactionDefinition definition) {
    super.doBegin(transaction, definition);
    String tenant = pending.get();
    pending.remove();
    Object holder = TransactionSynchronizationManager.getResource(obtainDataSource());
    if (holder instanceof ConnectionHolder connectionHolder && tenant != null) {
      tenantAtBegin.put(connectionHolder, tenant);
    }
  }

  /** The tenant the current transaction was started with, if known. */
  Optional<String> tenantOfCurrentTransaction() {
    Object holder = TransactionSynchronizationManager.getResource(obtainDataSource());
    return holder instanceof ConnectionHolder connectionHolder
        ? Optional.ofNullable(tenantAtBegin.get(connectionHolder))
        : Optional.empty();
  }
}
