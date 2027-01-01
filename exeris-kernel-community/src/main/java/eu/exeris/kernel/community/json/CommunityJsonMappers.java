/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.ServiceLoader;

/**
 * Assembles the {@code tools.jackson} JSON mapper for a given {@link JsonMapperScope}, applying any
 * {@link JsonMapperCustomizer}s discovered via {@link ServiceLoader} (ADR-052).
 *
 * <p>The concrete Community codec drivers accept an injected {@link ObjectMapper} in their
 * constructors; the providers call {@link #forScope(JsonMapperScope)} to obtain that mapper instead
 * of hardcoding {@code new ObjectMapper()}, giving applications a customization seam without any
 * change to SPI, the driver classes, or generated code.
 *
 * <h2>Defaults</h2>
 * <p>Every scope refuses a value of the wrong JSON type: a fraction into an integer; a number or boolean
 * into a string; a boolean into a number and back; a quoted number or boolean; a number into an enum; an
 * empty string into anything but a string; a number or numeric timestamp into a {@code java.time} type
 * (ADR-052 amendment A1). Those defaults are set on the builder before any customizer runs, so a
 * customizer can relax them, scope by scope. Serialization is Jackson's default.
 *
 * @since 0.10
 */
public final class CommunityJsonMappers {

    /** Discovered once at class-init; immutable thereafter (single-writer JLS static-init guarantee). */
    private static final List<JsonMapperCustomizer> CUSTOMIZERS = discover();

    private CommunityJsonMappers() {
    }

    /**
     * Builds the JSON mapper for {@code scope}, applying any registered customizers.
     *
     * @param scope the codec scope to assemble a mapper for; never {@code null}
     * @return the mapper with the kernel's binding defaults and the applicable customizers
     */
    public static ObjectMapper forScope(JsonMapperScope scope) {
        return apply(scope, CUSTOMIZERS);
    }

    /**
     * Core assembly logic against an explicit customizer list (package-private for testability —
     * bypasses {@link ServiceLoader}).
     *
     * @param scope       the codec scope; never {@code null}
     * @param customizers the candidate customizers; never {@code null}
     * @return the assembled mapper
     */
    /* default */ static ObjectMapper apply(JsonMapperScope scope, List<JsonMapperCustomizer> customizers) {
        Objects.requireNonNull(scope, "scope must not be null");
        List<JsonMapperCustomizer> applicable = customizers.stream()
                .filter(customizer -> customizer.appliesTo(scope))
                .sorted(Comparator.comparingInt(JsonMapperCustomizer::order))
                .toList();
        // A misbehaving customizer fails fast at bootstrap; the customizer class shows in the trace.
        JsonMapper.Builder builder = JsonMapper.builder();
        StrictBinding.applyTo(builder);
        for (JsonMapperCustomizer customizer : applicable) {
            customizer.customize(scope, builder);
        }
        return builder.build();
    }

    /**
     * The customizers discovered via {@link ServiceLoader} (package-private for testability).
     *
     * @return an immutable snapshot of the discovered customizers
     */
    /* default */ static List<JsonMapperCustomizer> discovered() {
        return CUSTOMIZERS;
    }

    private static List<JsonMapperCustomizer> discover() {
        List<JsonMapperCustomizer> found = new ArrayList<>();
        for (JsonMapperCustomizer customizer : ServiceLoader.load(JsonMapperCustomizer.class)) {
            found.add(customizer);
        }
        return List.copyOf(found);
    }
}
