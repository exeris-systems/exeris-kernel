/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import com.fasterxml.jackson.annotation.JsonFormat;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.BeanProperty;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.EnumFeature;

/** Enums and booleans, which a number reaches only where the type or property declares it is written as one. */
final class NumberShapeGuards {

    private NumberShapeGuards() {
    }

    /**
     * Looks for a numeric shape on the property, then on the type.
     *
     * @return whether either declares one
     */
    /* default */ static boolean numeric(DeserializationContext context, BeanProperty property, Class<?> type,
            boolean declaredByType) {
        if (property == null) {
            return declaredByType;
        }
        JsonFormat.Value format = property.findPropertyFormat(context.getConfig(), type);
        return format != null && format.getShape().isNumeric() || declaredByType;
    }

    /** Reads the ordinal that {@code @JsonFormat(shape = NUMBER)} writes. */
    /* default */ static final class Enumeration extends StrictGuard {

        private final boolean numbers;

        /* default */ Enumeration(ValueDeserializer<?> delegate, boolean numbers) {
            super(delegate);
            this.numbers = numbers;
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
            return new Enumeration(delegate, numbers);
        }

        @Override
        /* default */ boolean refuses(JsonParser parser, DeserializationContext context) {
            return false;
        }

        @Override
        public ValueDeserializer<?> createContextual(DeserializationContext context, BeanProperty property) {
            ValueDeserializer<?> inner = context.handleSecondaryContextualization(getDelegatee(), property,
                    context.constructType(handledType()));
            return new Enumeration(inner, numeric(context, property, handledType(), numbers));
        }

        @Override
        public Object deserialize(JsonParser parser, DeserializationContext context) {
            if (!numbers || parser.currentToken() != JsonToken.VALUE_NUMBER_INT) {
                return super.deserialize(parser, context);
            }
            Object[] constants = handledType().getEnumConstants();
            int ordinal = parser.getIntValue();
            if (ordinal < 0 || ordinal >= constants.length) {
                refuse(context);
            }
            return constants[ordinal];
        }
    }

    /** Reads the 1 and 0 that {@code @JsonFormat(shape = NUMBER)} writes. */
    /* default */ static final class Booleans extends StrictGuard {

        private final boolean numbers;

        /* default */ Booleans(ValueDeserializer<?> delegate, boolean numbers) {
            super(delegate);
            this.numbers = numbers;
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
            return new Booleans(delegate, numbers);
        }

        @Override
        /* default */ boolean refuses(JsonParser parser, DeserializationContext context) {
            return false;
        }

        @Override
        public ValueDeserializer<?> createContextual(DeserializationContext context, BeanProperty property) {
            ValueDeserializer<?> inner = context.handleSecondaryContextualization(getDelegatee(), property,
                    context.constructType(handledType()));
            return new Booleans(inner, numeric(context, property, handledType(), false));
        }

        @Override
        public Object deserialize(JsonParser parser, DeserializationContext context) {
            if (!numbers || parser.currentToken() != JsonToken.VALUE_NUMBER_INT) {
                return super.deserialize(parser, context);
            }
            int value = parser.getIntValue();
            if (value != 0 && value != 1) {
                refuse(context);
            }
            return value == 1;
        }
    }

    /** An enum created from a string: a number or boolean would be turned into its text first. */
    /* default */ static final class StringCreator extends StrictGuard {

        /* default */ StringCreator(ValueDeserializer<?> delegate) {
            super(delegate);
        }

        @Override
        protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
            return new StringCreator(delegate);
        }

        @Override
        /* default */ boolean refuses(JsonParser parser, DeserializationContext context) {
            JsonToken token = parser.currentToken();
            return (token.isNumeric() || token.isBoolean())
                    && context.isEnabled(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS);
        }
    }
}
