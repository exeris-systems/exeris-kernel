/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonFormat;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.KeyDeserializer;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.ValueDeserializerModifier;
import tools.jackson.databind.deser.jdk.JDKFromStringDeserializer;
import tools.jackson.databind.deser.jdk.JDKKeyDeserializer;
import tools.jackson.databind.deser.jdk.NumberDeserializers;
import tools.jackson.databind.deser.std.FromStringDeserializer;
import tools.jackson.databind.ext.javatime.deser.DurationDeserializer;
import tools.jackson.databind.ext.javatime.deser.InstantDeserializer;
import tools.jackson.databind.ext.javatime.deser.JSR310StringParsableDeserializer;
import tools.jackson.databind.ext.javatime.deser.LocalDateDeserializer;
import tools.jackson.databind.ext.javatime.deser.LocalDateTimeDeserializer;
import tools.jackson.databind.ext.javatime.deser.LocalTimeDeserializer;
import tools.jackson.databind.ext.javatime.deser.MonthDayDeserializer;
import tools.jackson.databind.ext.javatime.deser.MonthDeserializer;
import tools.jackson.databind.ext.javatime.deser.OffsetTimeDeserializer;
import tools.jackson.databind.ext.javatime.deser.YearDeserializer;
import tools.jackson.databind.ext.javatime.deser.YearMonthDeserializer;
import tools.jackson.databind.type.ArrayType;

import java.time.Month;
import java.util.List;
import java.util.Set;
import javax.xml.datatype.XMLGregorianCalendar;

/**
 * Wraps the built-in deserializers that ignore the coercion settings.
 *
 * <p>A deserializer is wrapped only when it is Jackson's own: a {@code java.time} one by identity with
 * the instance Jackson registers, every other by its exact class. Anything an application registered,
 * a subclass or a converting deserializer included, is left alone.
 */
// Reading Jackson's own descriptions is the whole of a modifier.
// The class is one table from a Jackson deserializer to its guard, a branch for each kind.
@SuppressWarnings({"PMD.LawOfDemeter", "PMD.CyclomaticComplexity"})
final class StrictGuards extends ValueDeserializerModifier {

    private static final long serialVersionUID = 1L;
    private static final String ENUM = "tools.jackson.databind.deser.jdk.EnumDeserializer";
    private static final String CREATOR_ENUM = "tools.jackson.databind.deser.jdk.FactoryBasedEnumDeserializer";
    private static final String KEY_DESERIALIZER = JDKKeyDeserializer.class.getName();
    private static final String FROM_STRING = JDKFromStringDeserializer.class.getName();
    private static final String XML_PACKAGE_PREFIX = "tools.jackson.databind.ext.CoreXMLDeserializers$";

    private static final List<ValueDeserializer<?>> JAVA_TIME = List.of(
            InstantDeserializer.INSTANT, InstantDeserializer.OFFSET_DATE_TIME, InstantDeserializer.ZONED_DATE_TIME,
            DurationDeserializer.INSTANCE, LocalDateTimeDeserializer.INSTANCE, LocalDateDeserializer.INSTANCE,
            LocalTimeDeserializer.INSTANCE, MonthDeserializer.INSTANCE, MonthDayDeserializer.INSTANCE,
            OffsetTimeDeserializer.INSTANCE, JSR310StringParsableDeserializer.PERIOD,
            JSR310StringParsableDeserializer.ZONE_ID, JSR310StringParsableDeserializer.ZONE_OFFSET,
            YearDeserializer.INSTANCE, YearMonthDeserializer.INSTANCE);

    private static final Set<String> LEGACY_DATES = Set.of(
            "tools.jackson.databind.deser.jdk.JavaUtilDateDeserializer",
            "tools.jackson.databind.deser.jdk.JavaUtilCalendarDeserializer",
            "tools.jackson.databind.ext.sql.JavaSqlDateDeserializer",
            "tools.jackson.databind.ext.sql.JavaSqlTimestampDeserializer");

    @Override
    public ValueDeserializer<?> modifyDeserializer(DeserializationConfig config,
            BeanDescription.Supplier beanDescription, ValueDeserializer<?> deserializer) {
        return guard(beanDescription.getBeanClass(), deserializer);
    }

    @Override
    public ValueDeserializer<?> modifyEnumDeserializer(DeserializationConfig config, JavaType type,
            BeanDescription.Supplier beanDescription, ValueDeserializer<?> deserializer) {
        String name = deserializer.getClass().getName();
        if (JAVA_TIME.contains(deserializer)) {
            return new TemporalGuard(deserializer);
        }
        if (ENUM.equals(name)) {
            JsonFormat declared = beanDescription.get().getClassInfo().getAnnotation(JsonFormat.class);
            return new NumberShapeGuards.Enumeration(deserializer,
                    declared != null && declared.shape().isNumeric());
        }
        if (CREATOR_ENUM.equals(name)
                && hasStringCreator(beanDescription)) {
            return new NumberShapeGuards.StringCreator(deserializer);
        }
        return deserializer;
    }

    @Override
    public ValueDeserializer<?> modifyArrayDeserializer(DeserializationConfig config, ArrayType type,
            BeanDescription.Supplier beanDescription, ValueDeserializer<?> deserializer) {
        Class<?> raw = type.getRawClass();
        return raw == byte[].class || raw == double[].class || raw == float[].class
                ? new NumberGuards.Arrays(deserializer)
                : deserializer;
    }

    @Override
    public KeyDeserializer modifyKeyDeserializer(DeserializationConfig config, JavaType type,
            KeyDeserializer deserializer) {
        String name = deserializer.getClass().getName();
        // A Month key is read by Jackson's Month deserializer behind a DelegatingKD; any other DelegatingKD
        // wraps a value deserializer that says what its keys mean.
        if (name.startsWith(KEY_DESERIALIZER)
                && (!name.endsWith("$DelegatingKD") || type.getRawClass() == Month.class)
                && KeyGuard.guards(type.getRawClass())) {
            return new KeyGuard(deserializer, type.getRawClass());
        }
        return deserializer;
    }

    private static boolean hasStringCreator(BeanDescription.Supplier beanDescription) {
        return beanDescription.get().getFactoryMethods().stream()
                .anyMatch(method -> method.hasAnnotation(JsonCreator.class) && method.getParameterCount() == 1
                        && method.getRawParameterType(0) == String.class);
    }

    private static ValueDeserializer<?> guard(Class<?> type, ValueDeserializer<?> deserializer) {
        if (JAVA_TIME.contains(deserializer)) {
            return new TemporalGuard(deserializer);
        }
        String name = deserializer.getClass().getName();
        if (LEGACY_DATES.contains(name)
                || name.startsWith(XML_PACKAGE_PREFIX) && type == XMLGregorianCalendar.class) {
            return new TemporalGuard(deserializer);
        }
        if (name.startsWith("tools.jackson.databind.deser.jdk.UntypedObjectDeserializer")) {
            return new NumberGuards.OpenValue(deserializer);
        }
        if (isTextBacked(type, deserializer, name)) {
            return new TextGuard(deserializer);
        }
        return scalarGuard(deserializer);
    }

    /** The guard of a boolean or a number, or {@code deserializer} itself where it needs none. */
    private static ValueDeserializer<?> scalarGuard(ValueDeserializer<?> deserializer) {
        Class<?> built = deserializer.getClass();
        if (built == NumberDeserializers.BooleanDeserializer.class) {
            return new NumberShapeGuards.Booleans(deserializer, false);
        }
        if (built == NumberDeserializers.ByteDeserializer.class) {
            return new NumberGuards.Bytes(deserializer);
        }
        if (built == NumberDeserializers.FloatDeserializer.class
                || built == NumberDeserializers.DoubleDeserializer.class
                || built == NumberDeserializers.NumberDeserializer.class) {
            return new NumberGuards.Floating(deserializer);
        }
        return deserializer;
    }

    private static boolean isTextBacked(Class<?> type, ValueDeserializer<?> deserializer, String name) {
        boolean stockFromString = deserializer instanceof FromStringDeserializer<?>
                && (name.startsWith(FROM_STRING) || name.startsWith(XML_PACKAGE_PREFIX));
        return stockFromString || "tools.jackson.databind.deser.jdk.PatternDeserializer".equals(name)
                || type == StringBuilder.class || type == StringBuffer.class;
    }
}
