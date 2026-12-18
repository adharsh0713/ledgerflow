package com.ledgerflow.security;

import org.springframework.jdbc.datasource.DelegatingDataSource;

import javax.sql.DataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

/**
 * Row-Level Security enforcement at the connection level (SAAS §9.5).
 *
 * <p>Every connection checked out of the pool gets
 * {@code SET app.tenant_id = '<effective tenant>'} (session level), and
 * the setting is reset when the connection is returned, so a pooled
 * connection can never leak one tenant's context into another tenant's
 * request (DEMO-017). The effective tenant comes from
 * {@link TenantContextHolder}: an explicit tenant, the seeded default
 * tenant when nothing was set (direct service calls), or '' when the
 * holder is explicitly empty — '' matches no tenant_id, so RLS returns
 * no rows (fail closed, DEMO-016/§16.5 "missing context returns nothing").
 *
 * <p>Note on the spec: §9.5 prescribes {@code SET LOCAL} inside a
 * transaction. Connection checkout happens before the transaction starts
 * in this stack, and the wrapper guarantees the value is set on every
 * checkout and cleared on every return, which gives the same isolation
 * property for pooled connections; see docs/FIX_PROGRAM_PROGRESS.md.
 * The hosted database has a single DB user (the table owner), so
 * {@code FORCE ROW LEVEL SECURITY} in V4 is what makes the policies
 * apply to that user at all — there is no separate runtime role.
 */
public class TenantAwareDataSource extends DelegatingDataSource {

    public TenantAwareDataSource(DataSource delegate) {
        super(delegate);
    }

    @Override
    public Connection getConnection() throws SQLException {
        return wrap(super.getConnection());
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return wrap(super.getConnection(username, password));
    }

    private Connection wrap(Connection real) throws SQLException {
        setTenant(real);
        InvocationHandler handler = (proxy, method, args) -> {
            if ("close".equals(method.getName()) && (args == null || args.length == 0)) {
                try (Statement st = real.createStatement()) {
                    st.execute("RESET app.tenant_id");
                } catch (SQLException ignored) {
                    // Connection may already be broken; still close it.
                }
                return method.invoke(real, args);
            }
            if ("unwrap".equals(method.getName()) && args != null && args.length == 1
                    && args[0] == Connection.class) {
                return proxy;
            }
            if ("isWrapperFor".equals(method.getName()) && args != null && args.length == 1
                    && args[0] == Connection.class) {
                return true;
            }
            try {
                return method.invoke(real, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        };
        return (Connection) Proxy.newProxyInstance(
            TenantAwareDataSource.class.getClassLoader(),
            new Class<?>[]{Connection.class}, handler);
    }

    /** Visible for tests: the value a checkout would set for the current holder. */
    static String effectiveTenantValue() {
        UUID raw = TenantContextHolder.getRaw();
        if (raw == null) return TenantContextHolder.DEFAULT_TENANT_ID.toString();
        if (TenantContextHolder.NO_TENANT.equals(raw)) return "";
        return raw.toString();
    }

    private void setTenant(Connection real) throws SQLException {
        try (Statement st = real.createStatement()) {
            st.execute("SET app.tenant_id = '" + effectiveTenantValue() + "'");
        }
    }
}
