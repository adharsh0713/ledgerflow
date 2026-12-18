package com.ledgerflow.security;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;

/**
 * Wraps the auto-configured DataSource in a {@link TenantAwareDataSource}
 * so every pooled connection carries the RLS tenant context (SAAS §9.5).
 * Applied to Flyway's connections too; the migration-time value is the
 * default tenant, which is harmless because V4 enables RLS only as its
 * last step and later migrations must set the context explicitly (see V4).
 */
@Component
public class TenantDataSourceWrapper implements BeanPostProcessor {

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        if (bean instanceof DataSource ds && !(bean instanceof TenantAwareDataSource)) {
            return new TenantAwareDataSource(ds);
        }
        return bean;
    }
}
