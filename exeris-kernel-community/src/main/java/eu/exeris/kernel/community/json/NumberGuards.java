/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.util.JsonParserDelegate;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;

import java.math.BigInteger;
import java.util.Map;
import java.util.OptionalDouble;

/** Numeric targets that Jackson fills with part of a number: a narrower byte, an infinity, a rounded integer. */
// The parser is what a guard reads.
@SuppressWarnings("PMD.LawOfDemeter")
final class NumberGuards {

    private NumberGuards() {
    }

    private static boolean outsideByte(JsonParser parser) {
        if (parser.getNumberType() != JsonParser.NumberType.INT) {
            return true;
        }
        int value = parser.getIntValue();
        return value < Byte.MIN_VALUE || value > Byte.MAX_VALUE;
    }

    /** An integer must be held exactly; a decimal rounds, as it does in Java, but does not overflow. */
    private static boolean loses(JsonParser parser, boolean narrow) {
        return switch (parser.currentToken()) {
            case VALUE_NUMBER_INT -> parser.getNumberType() == JsonParser.NumberType.BIG_INTEGER
                    ? !holds(parser.getBigIntegerValue(), narrow)
                    : !holds(parser.getLongValue(), narrow);
            case VALUE_NUMBER_FLOAT -> narrow
                    ? Float.isInfinite((float) parser.getDoubleValue())
                    : Double.isInfinite(parser.getDoubleValue());
            default -> false;
        };
    }

    /**
     * Whether {@code float}, or else {@code double}, holds {@code value} exactly: its set bits span no more
     * than the significand, and its magnitude stays below the first power of two the type cannot reach.
     */
    /* default */ static boolean holds(BigInteger value, boolean narrow) {
        BigInteger magnitude = value.abs();
        int significantBits = magnitude.bitLength() - Math.max(magnitude.getLowestSetBit(), 0);
        return significantBits <= (narrow ? Float.PRECISION : Double.PRECISION)
                && magnitude.bitLength() <= (narrow ? Float.MAX_EXPONENT : Double.MAX_EXPONENT) + 1;
    }

    /** As {@link #holds(BigInteger, boolean)}, without an object per number. Every {@code long} is in range. */
    /* default */ static boolean holds(long value, boolean narrow) {
        long magnitude = Math.abs(value);
        int significantBits = Long.SIZE - Long.numberOfLeadingZeros(magnitude) - Long.numberOfTrailingZeros(magnitude);
        return significantBits <= (narrow ? Float.PRECISION : Double.PRECISION);
    }

    /** {@code byte} reads 128 to 255 as a negative number. */
    /* default */ static final class Bytes extends StrictGuard {

        /* default */ Bytes(ValueDeserializer<?> delegate) {
            super(delegate);
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
            return new Bytes(delegate);
        }

        @Override
        /* default */ boolean refuses(JsonParser parser, DeserializationContext context) {
            return parser.currentToken() == JsonToken.VALUE_NUMBER_INT && lossRefused(context)
                    && outsideByte(parser);
        }
    }

    /** {@code double}, {@code float}, {@code Number} and {@code OptionalDouble}. */
    /* default */ static final class Floating extends StrictGuard {

        /* default */ Floating(ValueDeserializer<?> delegate) {
            super(delegate);
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
            return new Floating(delegate);
        }

        @Override
        /* default */ boolean refuses(JsonParser parser, DeserializationContext context) {
            Class<?> target = handledType();
            JsonToken token = parser.currentToken();
            if (!lossRefused(context)) {
                return false;
            }
            if (target == float.class || target == Float.class) {
                return loses(parser, true);
            }
            if (target == double.class || target == Double.class || target == OptionalDouble.class) {
                return loses(parser, false);
            }
            // Number keeps an integer exactly, and a decimal too when BigDecimal is asked for.
            return token == JsonToken.VALUE_NUMBER_FLOAT
                    && !context.isEnabled(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS) && loses(parser, false);
        }
    }

    /** {@code byte[]}, {@code float[]} and {@code double[]}, whose elements Jackson reads itself. */
    /* default */ static final class Arrays extends StrictGuard {

        /* default */ Arrays(ValueDeserializer<?> delegate) {
            super(delegate);
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
            return new Arrays(delegate);
        }

        /** {@code float[]} and {@code double[]} read an empty string as an empty array whatever they are told. */
        @Override
        /* default */ boolean refuses(JsonParser parser, DeserializationContext context) {
            return handledType() != byte[].class && parser.currentToken() == JsonToken.VALUE_STRING
                    && scalarCoercionOff(context);
        }

        @Override
        public Object deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.currentToken() != JsonToken.START_ARRAY || !lossRefused(context)) {
                return super.deserialize(parser, context);
            }
            return getDelegatee().deserialize(new CheckedElements(parser, context), context);
        }

        /**
         * Shows the elements to the guard as the wrapped deserializer moves on to them, so that an array of
         * any length takes no heap beyond the one it is read into.
         */
        private final class CheckedElements extends JsonParserDelegate {

            private final DeserializationContext context;

            private CheckedElements(JsonParser parser, DeserializationContext context) {
                super(parser);
                this.context = context;
            }

            @Override
            public JsonToken nextToken() {
                JsonToken token = super.nextToken();
                if (token != null && losesElement(token)) {
                    refuse(context);
                }
                return token;
            }

            private boolean losesElement(JsonToken token) {
                Class<?> target = handledType();
                return target == byte[].class
                        ? token == JsonToken.VALUE_NUMBER_INT && outsideByte(delegate)
                        : loses(delegate, target == float[].class);
            }
        }
    }

    /** {@code Object} and {@code JsonNode}: a number too large for a double arrives as an infinity. */
    /* default */ static final class OpenValue extends StrictGuard {

        /* default */ OpenValue(ValueDeserializer<?> delegate) {
            super(delegate);
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
            return new OpenValue(delegate);
        }

        /** An infinity shows only in the value that was read. */
        @Override
        /* default */ boolean refuses(JsonParser parser, DeserializationContext context) {
            return false;
        }

        @Override
        public Object deserialize(JsonParser parser, DeserializationContext context) {
            Object value = super.deserialize(parser, context);
            if (lossRefused(context) && holdsInfinity(value)) {
                refuse(context);
            }
            return value;
        }

        /** A string {@code "Infinity"} stays a string here, so an infinite number came from a number. */
        private static boolean holdsInfinity(Object value) {
            return switch (value) {
                case Double number -> number.isInfinite();
                case Float number -> number.isInfinite();
                case JsonNode node -> isInfinite(node) || node.values().stream().anyMatch(OpenValue::holdsInfinity);
                case Map<?, ?> map -> map.values().stream().anyMatch(OpenValue::holdsInfinity);
                case Iterable<?> items -> anyInfinite(items);
                case Object[] items -> anyInfinite(java.util.Arrays.asList(items));
                case null, default -> false;
            };
        }

        private static boolean isInfinite(JsonNode node) {
            return (node.isDouble() || node.isFloat()) && Double.isInfinite(node.doubleValue());
        }

        private static boolean anyInfinite(Iterable<?> items) {
            for (Object item : items) {
                if (holdsInfinity(item)) {
                    return true;
                }
            }
            return false;
        }
    }
}
