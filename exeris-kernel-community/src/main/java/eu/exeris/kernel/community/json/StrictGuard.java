/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.deser.std.DelegatingDeserializer;
import tools.jackson.databind.jsontype.TypeDeserializer;
import tools.jackson.databind.type.LogicalType;

/**
 * Runs a check on the current token before the wrapped deserializer reads it. A check that itself fails
 * refuses the value, so that only a Jackson exception, which every decoder reports as documented, leaves it.
 */
abstract class StrictGuard extends DelegatingDeserializer {

    /* default */ static final String REFUSED = "a JSON value of this type is not converted into the target type";

    /* default */ StrictGuard(ValueDeserializer<?> delegate) {
        super(delegate);
    }

    /**
     * Judges the current token before it is read.
     *
     * @return whether the value at the current token would be changed or guessed by reading it
     */
    /* default */ abstract boolean refuses(JsonParser parser, DeserializationContext context);

    // A check that fails for any reason refuses, so that no other exception type leaves the decoder.
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    /* default */ final void check(JsonParser parser, DeserializationContext context) {
        boolean refused;
        try {
            refused = refuses(parser, context);
        } catch (JacksonException failure) {
            throw failure;
        } catch (RuntimeException _) {
            refused = true;
        }
        if (refused) {
            refuse(context);
        }
    }

    /* default */ final void refuse(DeserializationContext context) {
        Class<?> target = handledType();
        context.reportInputMismatch(target == null ? Object.class : target, REFUSED);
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

    /**
     * Reads the one switch for a value the target would hold only in part.
     *
     * @return whether such a value is refused
     */
    /* default */ static boolean lossRefused(DeserializationContext context) {
        return !context.isEnabled(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    }

    /** An optional leading sign, then digits and dots only. */
    /* default */ static boolean isNumber(String text) {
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
