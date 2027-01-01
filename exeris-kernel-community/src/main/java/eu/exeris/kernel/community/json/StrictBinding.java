/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.deser.jackson.JsonNodeDeserializer;
import tools.jackson.databind.ext.jdk8.OptionalDoubleDeserializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.type.LogicalType;

import java.net.URI;
import java.util.Locale;
import java.util.OptionalDouble;
import java.util.regex.Pattern;

/**
 * The binding defaults of every {@link JsonMapperScope}: no conversion changes a value or guesses one
 * (ADR-052 amendment A1).
 *
 * <p>Most of it is Jackson configuration. The rest is {@link StrictGuards}, for the targets whose built-in
 * deserializer never consults that configuration. Each guard reads a setting of the mapper, so a
 * {@link JsonMapperCustomizer} that restores the setting switches the guard off:
 *
 * <ul>
 *   <li>{@code ACCEPT_FLOAT_AS_INT} — a value the target would hold only in part;</li>
 *   <li>{@code ALLOW_COERCION_OF_SCALARS} — a string read as a number;</li>
 *   <li>{@code FAIL_ON_NUMBERS_FOR_ENUMS} — a number read as an enum;</li>
 *   <li>the coercion action of the shape — everything else.</li>
 * </ul>
 *
 * <p>What the kernel's own encoder writes must read back, so these stay legal: an integer for {@code Year}
 * and for {@code Month}, the strings {@code "NaN"} and the spellings of infinity for a floating-point
 * value, and the empty string for {@code URI}, {@code Locale} and {@code Pattern}.
 */
final class StrictBinding {

    private StrictBinding() {
    }

    /**
     * Applies the strict defaults. Runs before the customizers, so that they can override any of it.
     *
     * @param builder the builder of a kernel mapper
     */
    /* default */ static void applyTo(JsonMapper.Builder builder) {
        builder.disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION);
        for (LogicalType type : LogicalType.values()) {
            // An empty string is a value of a string, of binary (base64) and of an untyped target only.
            if (type != LogicalType.Textual && type != LogicalType.Binary && type != LogicalType.Untyped) {
                refuse(builder, type, CoercionInputShape.EmptyString);
            }
        }
        // These three are written as the empty string when they are empty.
        for (Class<?> writtenEmpty : new Class<?>[] {URI.class, Locale.class, Pattern.class}) {
            builder.withCoercionConfig(writtenEmpty,
                    config -> config.setCoercion(CoercionInputShape.EmptyString, CoercionAction.TryConvert));
        }
        refuse(builder, LogicalType.Textual,
                CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean);
        refuse(builder, LogicalType.Integer, CoercionInputShape.String, CoercionInputShape.Boolean);
        refuse(builder, LogicalType.Float, CoercionInputShape.String, CoercionInputShape.Boolean);
        refuse(builder, LogicalType.Boolean,
                CoercionInputShape.String, CoercionInputShape.Integer, CoercionInputShape.Float);
        refuse(builder, LogicalType.DateTime, CoercionInputShape.Integer, CoercionInputShape.Float,
                CoercionInputShape.Boolean, CoercionInputShape.Array);
        refuse(builder, LogicalType.Enum, CoercionInputShape.Integer);
        builder.addModule(guards());
    }

    /**
     * The guards as a module. Jackson passes neither {@code OptionalDouble} nor the tree types through a
     * deserializer modifier, so those are registered outright; an application's own registration, added
     * later, still replaces them.
     */
    @SuppressWarnings("unchecked")
    private static SimpleModule guards() {
        SimpleModule module = new SimpleModule("exeris-strict-binding");
        module.setDeserializerModifier(new StrictGuards());
        module.addDeserializer(OptionalDouble.class,
                (ValueDeserializer<OptionalDouble>) (ValueDeserializer<?>)
                        new NumberGuards.Floating(new OptionalDoubleDeserializer()));
        tree(module, JsonNode.class);
        tree(module, ObjectNode.class);
        tree(module, ArrayNode.class);
        return module;
    }

    @SuppressWarnings("unchecked")
    private static void tree(SimpleModule module, Class<?> type) {
        module.addDeserializer((Class<Object>) type,
                (ValueDeserializer<Object>) (ValueDeserializer<?>)
                        new NumberGuards.OpenValue(JsonNodeDeserializer.getDeserializer(type)));
    }

    private static void refuse(JsonMapper.Builder builder, LogicalType type, CoercionInputShape... shapes) {
        builder.withCoercionConfig(type, config -> {
            for (CoercionInputShape shape : shapes) {
                config.setCoercion(shape, CoercionAction.Fail);
            }
        });
    }
}
