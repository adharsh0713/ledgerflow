package com.ledgerflow.config;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.type.LogicalType;

/**
 * Strict integer deserialization (audit LF-005).
 *
 * Money is integer paise (ADR 0001), but Jackson's default coercion
 * silently truncated a JSON float ({@code "amountPaise": 100.5} became
 * 100) and parsed a JSON string ({@code "5000"} became 5000) into the
 * {@code long} amount fields — silently altering a client's amount is
 * a financial hazard. For every integer-typed field, a float or string
 * input shape now FAILS deserialization, which
 * {@code GlobalExceptionHandler} maps to 400. Genuine JSON integers,
 * and an omitted/null optional amount, are unaffected.
 */
@Configuration
public class JacksonConfig {

    @Bean
    public JsonMapperBuilderCustomizer strictIntegerCoercion() {
        return builder -> builder.withCoercionConfig(LogicalType.Integer, cfg -> cfg
            .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
            .setCoercion(CoercionInputShape.String, CoercionAction.Fail));
    }
}
