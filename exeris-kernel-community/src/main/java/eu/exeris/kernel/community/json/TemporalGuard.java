/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import com.fasterxml.jackson.annotation.JsonFormat;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.type.LogicalType;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.Month;
import java.time.OffsetDateTime;
import java.time.Year;
import java.time.ZonedDateTime;
import java.util.Calendar;
import javax.xml.datatype.XMLGregorianCalendar;

/**
 * Dates and times, {@code java.time} and the types that predate it: no number, boolean or numeric
 * timestamp in any spelling, and no date-time or zoned text into a type that would drop a part of it.
 * {@code Year} and {@code Month} read an integer, which is how the encoder writes them.
 *
 * <p>A property's own {@code @JsonFormat} keeps what it declares and no more: a numeric shape reads
 * numbers, the array shape reads arrays, a pattern says what a string means.
 */
final class TemporalGuard extends StrictGuard {

    private final boolean pattern;
    private final boolean numbers;
    private final boolean arrays;

    /* default */ TemporalGuard(ValueDeserializer<?> delegate) {
        this(delegate, false, false, false);
    }

    private TemporalGuard(ValueDeserializer<?> delegate, boolean pattern, boolean numbers, boolean arrays) {
        super(delegate);
        this.pattern = pattern;
        this.numbers = numbers;
        this.arrays = arrays;
    }

    @Override
    protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
        return new TemporalGuard(delegate, pattern, numbers, arrays);
    }

    @Override
    public ValueDeserializer<?> createContextual(DeserializationContext context, BeanProperty property) {
        ValueDeserializer<?> inner = context.handleSecondaryContextualization(getDelegatee(), property,
                context.constructType(handledType()));
        JsonFormat.Value format = property == null ? null
                : property.findPropertyFormat(context.getConfig(), handledType());
        if (format == null) {
            return inner.equals(getDelegatee()) ? this : newDelegatingInstance(inner);
        }
        return new TemporalGuard(inner, format.hasPattern(), format.getShape().isNumeric(),
                format.getShape() == JsonFormat.Shape.ARRAY);
    }

    @Override
    /* default */ boolean refuses(JsonParser parser, DeserializationContext context) {
        Class<?> target = handledType();
        return switch (parser.currentToken()) {
            case VALUE_NUMBER_INT -> !numbers && target != Year.class && target != Month.class
                    && fails(context, LogicalType.DateTime, target, CoercionInputShape.Integer);
            case VALUE_NUMBER_FLOAT -> !numbers
                    && fails(context, LogicalType.DateTime, target, CoercionInputShape.Float);
            case VALUE_TRUE, VALUE_FALSE -> fails(context, LogicalType.DateTime, target, CoercionInputShape.Boolean);
            case START_ARRAY -> !arrays && fails(context, LogicalType.DateTime, target, CoercionInputShape.Array);
            case VALUE_STRING -> !pattern && reinterprets(target, parser.getString().trim(), context);
            default -> false;
        };
    }

    private static boolean reinterprets(Class<?> target, String text, DeserializationContext context) {
        return scalarCoercionOff(context) && readsDigitsAsANumber(target) && isNumber(text)
                || lossRefused(context) && dropsAPart(target, text);
    }

    /** A string of digits is an epoch value to these, and a month number to {@code Month}. */
    private static boolean readsDigitsAsANumber(Class<?> target) {
        return target == Instant.class || target == OffsetDateTime.class || target == ZonedDateTime.class
                || target == Month.class || Calendar.class.isAssignableFrom(target)
                || isLegacyDate(target) || target == XMLGregorianCalendar.class;
    }

    // CHECKSTYLE:OFF - java.util.Date is a target the contract covers
    private static boolean isLegacyDate(Class<?> target) {
        return java.util.Date.class.isAssignableFrom(target);
    }
    // CHECKSTYLE:ON

    private static boolean dropsAPart(Class<?> target, String text) {
        boolean zulu = text.endsWith("Z") || text.endsWith("z");
        if (target == LocalDate.class || target == LocalTime.class) {
            return zulu || text.indexOf('T') >= 0 || text.indexOf('t') >= 0;
        }
        return target == LocalDateTime.class && zulu;
    }
}
