/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import com.fasterxml.jackson.annotation.JsonFormat;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.deser.ValueDeserializerModifier;
import tools.jackson.databind.deser.std.DelegatingDeserializer;
import tools.jackson.databind.deser.std.FromStringDeserializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.jsontype.TypeDeserializer;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.type.ArrayType;
import tools.jackson.databind.type.LogicalType;

/**
 * The binding defaults of every {@link JsonMapperScope}: a value of the wrong JSON type is refused, not
 * converted (ADR-052 amendment A1).
 *
 * <p>Most of it is Jackson configuration. The rest is a deserializer guard, for the targets whose
 * built-in deserializer never consults that configuration: the {@code java.time} types, the string-backed
 * types and {@code double[]} / {@code float[]}. The guard reads the same settings, so a
 * {@link JsonMapperCustomizer} that restores them switches the guard off too.
 *
 * <p>What the kernel's own encoder writes must read back, so three forms that look like conversions stay
 * legal: an integer for {@code Year} and for {@code Month}, and {@code "NaN"}, {@code "Infinity"} and
 * {@code "-Infinity"} for a floating-point value, which JSON has no other way to carry.
 */
final class StrictBinding {

    private static final String REFUSED = "a JSON value of this type is not converted into the target type";
    private static final String JACKSON_PACKAGE = "tools.jackson.";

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
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
        for (LogicalType type : LogicalType.values()) {
            // An empty string is a value of a string, of binary (base64) and of an untyped target only.
            if (type != LogicalType.Textual && type != LogicalType.Binary && type != LogicalType.Untyped) {
                refuse(builder, type, CoercionInputShape.EmptyString);
            }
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
        builder.addModule(new SimpleModule("exeris-strict-request-binding")
                .setDeserializerModifier(new Guards()));
    }

    private static void refuse(JsonMapper.Builder builder, LogicalType type, CoercionInputShape... shapes) {
        builder.withCoercionConfig(type, config -> {
            for (CoercionInputShape shape : shapes) {
                config.setCoercion(shape, CoercionAction.Fail);
            }
        });
    }

    /** Wraps the built-in deserializers that ignore the coercion settings. An application's own are left alone. */
    private static final class Guards extends ValueDeserializerModifier {

        private static final long serialVersionUID = 1L;

        @Override
        public ValueDeserializer<?> modifyDeserializer(DeserializationConfig config,
                BeanDescription.Supplier beanDescription, ValueDeserializer<?> deserializer) {
            return guard(beanDescription.getBeanClass(), deserializer);
        }

        @Override
        public ValueDeserializer<?> modifyEnumDeserializer(DeserializationConfig config, JavaType type,
                BeanDescription.Supplier beanDescription, ValueDeserializer<?> deserializer) {
            return guard(type.getRawClass(), deserializer);
        }

        @Override
        public ValueDeserializer<?> modifyArrayDeserializer(DeserializationConfig config, ArrayType type,
                BeanDescription.Supplier beanDescription, ValueDeserializer<?> deserializer) {
            Class<?> raw = type.getRawClass();
            return raw == double[].class || raw == float[].class
                    ? new FloatingArrayGuard(deserializer)
                    : deserializer;
        }

        private static ValueDeserializer<?> guard(Class<?> type, ValueDeserializer<?> deserializer) {
            if (!deserializer.getClass().getName().startsWith(JACKSON_PACKAGE)) {
                return deserializer;
            }
            if (type.getPackageName().startsWith("java.time")) {
                // DayOfWeek is bound as an enum, which the settings reach.
                return type == java.time.DayOfWeek.class ? deserializer : new TemporalGuard(deserializer);
            }
            if (deserializer instanceof FromStringDeserializer<?>
                    || type == StringBuilder.class || type == StringBuffer.class) {
                return new TextGuard(deserializer);
            }
            return deserializer;
        }
    }

    /** Runs a check on the current token before the wrapped deserializer reads it. */
    private abstract static class Guard extends DelegatingDeserializer {

        /* default */ Guard(ValueDeserializer<?> delegate) {
            super(delegate);
        }

        /* default */ abstract boolean refuses(JsonParser parser, DeserializationContext context);

        private void check(JsonParser parser, DeserializationContext context) {
            if (refuses(parser, context)) {
                context.reportInputMismatch(handledType(), REFUSED);
            }
        }

        @Override
        public Object deserialize(JsonParser parser, DeserializationContext context) {
            check(parser, context);
            return super.deserialize(parser, context);
        }

        @Override
        public Object deserializeWithType(JsonParser parser, DeserializationContext context,
                TypeDeserializer typeDeserializer) {
            check(parser, context);
            return super.deserializeWithType(parser, context, typeDeserializer);
        }

        /* default */ static boolean fails(DeserializationContext context, LogicalType type, Class<?> target,
                CoercionInputShape shape) {
            return context.findCoercionAction(type, target, shape) == CoercionAction.Fail;
        }

        /* default */ static boolean scalarCoercionOff(DeserializationContext context) {
            return !context.isEnabled(MapperFeature.ALLOW_COERCION_OF_SCALARS);
        }
    }

    /** {@code java.time}: no number, boolean or numeric timestamp, in any spelling. {@code Year} and
     * {@code Month} read an integer, which is how the encoder writes them. */
    private static final class TemporalGuard extends Guard {

        /* default */ TemporalGuard(ValueDeserializer<?> delegate) {
            super(delegate);
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
            return new TemporalGuard(delegate);
        }

        /** A property that declares its own {@code @JsonFormat} pattern or shape says what it reads. */
        @Override
        public ValueDeserializer<?> createContextual(DeserializationContext context, BeanProperty property) {
            if (property != null) {
                JsonFormat.Value format = property.findPropertyFormat(context.getConfig(), handledType());
                if (format.hasPattern() || format.hasShape()) {
                    return context.handleSecondaryContextualization(getDelegatee(), property,
                            context.constructType(handledType()));
                }
            }
            return super.createContextual(context, property);
        }

        @Override
        /* default */ boolean refuses(JsonParser parser, DeserializationContext context) {
            Class<?> target = handledType();
            JsonToken token = parser.currentToken();
            return switch (token) {
                case VALUE_NUMBER_INT -> target != java.time.Year.class && target != java.time.Month.class
                        && fails(context, LogicalType.DateTime, target, CoercionInputShape.Integer);
                case VALUE_NUMBER_FLOAT -> fails(context, LogicalType.DateTime, target, CoercionInputShape.Float);
                case VALUE_TRUE, VALUE_FALSE ->
                        fails(context, LogicalType.DateTime, target, CoercionInputShape.Boolean);
                case START_ARRAY -> fails(context, LogicalType.DateTime, target, CoercionInputShape.Array);
                case VALUE_STRING -> scalarCoercionOff(context) && isNumericTimestamp(target, parser.getString());
                default -> false;
            };
        }

        /**
         * A string of digits is an epoch value to the instant types and a month number to {@code Month}.
         * To {@code Year} it is the ISO-8601 text.
         */
        private static boolean isNumericTimestamp(Class<?> target, String text) {
            return readsDigitsAsANumber(target) && isNumber(text.trim());
        }

        private static boolean readsDigitsAsANumber(Class<?> target) {
            return target == java.time.Instant.class || target == java.time.OffsetDateTime.class
                    || target == java.time.ZonedDateTime.class || target == java.time.Month.class;
        }

        /** An optional leading sign, then digits and dots only. */
        private static boolean isNumber(String text) {
            int start = text.startsWith("-") || text.startsWith("+") ? 1 : 0;
            boolean digit = false;
            for (int i = start; i < text.length(); i++) {
                char character = text.charAt(i);
                if (character >= '0' && character <= '9') {
                    digit = true;
                } else if (character != '.' && character != '+') {
                    return false;
                }
            }
            return digit;
        }
    }

    /** String-backed types such as {@code URI} or {@code StringBuilder}: no number or boolean. */
    private static final class TextGuard extends Guard {

        /* default */ TextGuard(ValueDeserializer<?> delegate) {
            super(delegate);
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
            return new TextGuard(delegate);
        }

        @Override
        /* default */ boolean refuses(JsonParser parser, DeserializationContext context) {
            Class<?> target = handledType();
            return switch (parser.currentToken()) {
                case VALUE_NUMBER_INT -> fails(context, LogicalType.Textual, target, CoercionInputShape.Integer);
                case VALUE_NUMBER_FLOAT -> fails(context, LogicalType.Textual, target, CoercionInputShape.Float);
                case VALUE_TRUE, VALUE_FALSE ->
                        fails(context, LogicalType.Textual, target, CoercionInputShape.Boolean);
                default -> false;
            };
        }
    }

    /** {@code double[]} and {@code float[]} read an empty string as an empty array whatever they are told. */
    private static final class FloatingArrayGuard extends Guard {

        /* default */ FloatingArrayGuard(ValueDeserializer<?> delegate) {
            super(delegate);
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
            return new FloatingArrayGuard(delegate);
        }

        @Override
        /* default */ boolean refuses(JsonParser parser, DeserializationContext context) {
            // The setting is read, not a coercion action: unset, the action of an array is already Fail.
            return parser.currentToken() == JsonToken.VALUE_STRING && scalarCoercionOff(context);
        }
    }
}
