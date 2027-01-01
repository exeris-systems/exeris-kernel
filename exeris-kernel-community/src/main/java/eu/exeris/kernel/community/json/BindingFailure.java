/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import tools.jackson.core.JacksonException;
import tools.jackson.core.TokenStreamLocation;

import java.lang.reflect.RecordComponent;

/**
 * What a codec keeps of a failed decode: its kind, where in the document it happened, which record
 * components led there, and the stack. No message and no cause of Jackson's is carried over, because
 * either can quote the document. A path step that is not a record component, a map key or the property of
 * a class or a renamed property, is written as {@code ?}.
 *
 * @since 1.0
 */
public final class BindingFailure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private BindingFailure(String message) {
        super(message, null, false, true);
    }

    /**
     * Describes {@code failure} without anything the document said.
     *
     * @param failure the Jackson failure
     * @return a throwable to use as the cause of the codec's own exception
     */
    public static BindingFailure describing(JacksonException failure) {
        StringBuilder message = new StringBuilder(failure.getClass().getSimpleName());
        TokenStreamLocation location = failure.getLocation();
        if (location != null) {
            message.append(" at line ").append(location.getLineNr())
                    .append(", column ").append(location.getColumnNr());
        }
        if (!failure.getPath().isEmpty()) {
            message.append(", path $");
            for (JacksonException.Reference step : failure.getPath()) {
                appendStep(message, step);
            }
        }
        BindingFailure sanitized = new BindingFailure(message.toString());
        sanitized.setStackTrace(failure.getStackTrace());
        return sanitized;
    }

    /** A name is written only when the target type declares it; a map key is request content. */
    private static void appendStep(StringBuilder message, JacksonException.Reference step) {
        if (step.getIndex() >= 0) {
            message.append('[').append(step.getIndex()).append(']');
            return;
        }
        Class<?> owner = ownerOf(step.from());
        String name = "?";
        if (owner != null && owner.isRecord()) {
            for (RecordComponent component : owner.getRecordComponents()) {
                if (component.getName().equals(step.getPropertyName())) {
                    name = component.getName();
                }
            }
        }
        message.append('.').append(name);
    }

    /** The class a path step belongs to: Jackson names it or hands over an instance of it. */
    private static Class<?> ownerOf(Object from) {
        if (from == null || from instanceof Class<?>) {
            return (Class<?>) from;
        }
        return from.getClass();
    }
}
