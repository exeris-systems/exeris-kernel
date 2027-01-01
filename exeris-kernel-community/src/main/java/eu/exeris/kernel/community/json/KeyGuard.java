/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.KeyDeserializer;
import tools.jackson.databind.MapperFeature;

import java.math.BigInteger;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.Month;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.Set;

/** The rules of {@link StrictGuards} for a map key, which is always text. */
final class KeyGuard extends KeyDeserializer {

    // CHECKSTYLE:OFF - java.util.Date is a target the contract covers
    private static final Set<Class<?>> NUMBERED_DATES = Set.of(Month.class, Instant.class, OffsetDateTime.class,
            ZonedDateTime.class, java.util.Date.class, Calendar.class, GregorianCalendar.class, java.sql.Date.class,
            Timestamp.class, Time.class);
    // CHECKSTYLE:ON
    private static final Set<Class<?>> NARROW = Set.of(byte.class, Byte.class);
    private static final Set<Class<?>> FLOATS = Set.of(float.class, Float.class);
    private static final Set<Class<?>> DOUBLES = Set.of(double.class, Double.class);

    /** The significant digits of the largest {@code byte}, {@code float} and {@code double}. */
    private static final int BYTE_DIGITS = 3;
    private static final int FLOAT_DIGITS = 39;
    private static final int DOUBLE_DIGITS = 309;

    private final KeyDeserializer delegate;
    private final Class<?> target;

    /* default */ KeyGuard(KeyDeserializer delegate, Class<?> target) {
        super();
        this.delegate = delegate;
        this.target = target;
    }

    /* default */ static boolean guards(Class<?> target) {
        return NUMBERED_DATES.contains(target) || NARROW.contains(target) || FLOATS.contains(target)
                || DOUBLES.contains(target);
    }

    @Override
    public void resolve(DeserializationContext context) {
        delegate.resolve(context);
    }

    @Override
    // Whatever fails while looking at the key is the delegate's to report, never to escape from here.
    @SuppressWarnings("PMD.AvoidCatchingGenericException")
    public Object deserializeKey(String key, DeserializationContext context) {
        boolean refused;
        try {
            refused = refuses(key.trim(), context);
        } catch (JacksonException failure) {
            throw failure;
        } catch (RuntimeException _) {
            // Not a number: the delegate says what is wrong with it.
            refused = false;
        }
        if (refused) {
            context.reportInputMismatch(target, StrictGuard.REFUSED);
        }
        return delegate.deserializeKey(key, context);
    }

    private boolean refuses(String key, DeserializationContext context) {
        if (NUMBERED_DATES.contains(target)) {
            return !context.isEnabled(MapperFeature.ALLOW_COERCION_OF_SCALARS) && StrictGuard.isNumber(key);
        }
        if (context.isEnabled(DeserializationFeature.ACCEPT_FLOAT_AS_INT)) {
            return false;
        }
        if (NARROW.contains(target)) {
            return exceedsByte(key);
        }
        return loses(key, FLOATS.contains(target));
    }

    // Text that is no number exceeds nothing here; the delegate says what is wrong with it.
    /* default */ static boolean exceedsByte(String key) {
        try {
            return hasMoreDigitsThan(BYTE_DIGITS, key) || new BigInteger(key).bitLength() >= Byte.SIZE;
        } catch (NumberFormatException _) {
            return false;
        }
    }

    /* default */ static boolean loses(String key, boolean narrow) {
        if (StrictGuard.isNumber(key) && key.indexOf('.') < 0) {
            return hasMoreDigitsThan(narrow ? FLOAT_DIGITS : DOUBLE_DIGITS, key)
                    || !NumberGuards.holds(new BigInteger(key), narrow);
        }
        double value;
        try {
            value = Double.parseDouble(key);
        } catch (NumberFormatException _) {
            return false;
        }
        boolean infinite = narrow ? Float.isInfinite((float) value) : Double.isInfinite(value);
        // "Infinity" itself is a value; only digits can overflow into it.
        return infinite && key.chars().anyMatch(Character::isDigit);
    }

    /** Asked before the key becomes a {@link BigInteger}, whose cost grows with the square of its length. */
    private static boolean hasMoreDigitsThan(int most, String key) {
        int start = key.startsWith("-") || key.startsWith("+") ? 1 : 0;
        while (start < key.length() && key.charAt(start) == '0') {
            start++;
        }
        return key.length() - start > most;
    }
}
