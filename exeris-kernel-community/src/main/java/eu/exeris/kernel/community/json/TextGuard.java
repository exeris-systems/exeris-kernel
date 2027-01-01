/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.type.LogicalType;

import java.util.regex.Pattern;

/** String-backed types such as {@code URI} or {@code StringBuilder}: no number or boolean. */
final class TextGuard extends StrictGuard {

    /* default */ TextGuard(ValueDeserializer<?> delegate) {
        super(delegate);
    }

    @Override
    protected ValueDeserializer<?> newDelegatingInstance(ValueDeserializer<?> delegate) {
        return new TextGuard(delegate);
    }

    /** Jackson reads the empty string into a {@code Pattern} as {@code null}; it was written for a pattern. */
    @Override
    public Object deserialize(JsonParser parser, DeserializationContext context) {
        if (handledType() == Pattern.class && parser.currentToken() == JsonToken.VALUE_STRING
                && parser.getStringLength() == 0 && scalarCoercionOff(context)) {
            return Pattern.compile("");
        }
        return super.deserialize(parser, context);
    }

    @Override
    /* default */ boolean refuses(JsonParser parser, DeserializationContext context) {
        Class<?> target = handledType();
        return switch (parser.currentToken()) {
            case VALUE_NUMBER_INT -> fails(context, LogicalType.Textual, target, CoercionInputShape.Integer);
            case VALUE_NUMBER_FLOAT -> fails(context, LogicalType.Textual, target, CoercionInputShape.Float);
            case VALUE_TRUE, VALUE_FALSE -> fails(context, LogicalType.Textual, target, CoercionInputShape.Boolean);
            default -> false;
        };
    }
}
