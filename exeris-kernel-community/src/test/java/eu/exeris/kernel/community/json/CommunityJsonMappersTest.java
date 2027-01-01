/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.json;

import com.fasterxml.jackson.annotation.JsonCreator;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.deser.std.StdConvertingDeserializer;
import tools.jackson.databind.ext.javatime.deser.LocalDateDeserializer;
import tools.jackson.databind.util.StdConverter;
import java.time.format.DateTimeFormatter;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.deser.std.StdDeserializer;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.Month;
import java.time.MonthDay;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.Period;
import java.time.Year;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unit tests for the ADR-052 mapper-assembly logic ({@link CommunityJsonMappers#apply}),
 * exercised against explicit customizer lists (no {@link java.util.ServiceLoader}).
 */
class CommunityJsonMappersTest {

    private record Sample(String name, int value) {
    }

    private static final Sample SAMPLE = new Sample("widget", 42);

    @ParameterizedTest
    @EnumSource(JsonMapperScope.class)
    void noCustomizerSerializesLikeABareMapper(JsonMapperScope scope) {
        byte[] viaSeam = CommunityJsonMappers.apply(scope, List.of()).writeValueAsBytes(SAMPLE);
        byte[] viaBareMapper = new ObjectMapper().writeValueAsBytes(SAMPLE);

        assertThat(viaSeam).isEqualTo(viaBareMapper);
    }

    @ParameterizedTest
    @EnumSource(JsonMapperScope.class)
    void everyScopeRefusesAFractionForAnInteger(JsonMapperScope scope) {
        ObjectMapper mapper = CommunityJsonMappers.apply(scope, List.of());

        assertThatThrownBy(() -> mapper.readValue("{\"value\":12.7}", Sample.class))
                .isInstanceOf(DatabindException.class);
    }

    @ParameterizedTest
    @EnumSource(JsonMapperScope.class)
    void theMigrationGuideCustomizerRestoresTheJacksonDefaults(JsonMapperScope scope) {
        ObjectMapper restored = CommunityJsonMappers.apply(scope, List.of(new LenientBinding()));
        ObjectMapper bare = new ObjectMapper();

        for (Class<?> target : COERCION_TARGETS) {
            for (String json : COERCION_INPUTS) {
                assertThat(outcome(restored, json, target))
                        .as("%s from %s", target.getSimpleName(), json)
                        .isEqualTo(outcome(bare, json, target));
            }
        }
    }

    @Test
    void aCustomizerLimitedToOneScopeLeavesTheOthersStrict() {
        List<JsonMapperCustomizer> lenientResponses = List.of(new LenientResponses());

        ObjectMapper responses = CommunityJsonMappers.apply(JsonMapperScope.HTTP_RESPONSE_DECODE, lenientResponses);
        ObjectMapper events = CommunityJsonMappers.apply(JsonMapperScope.EVENTS, lenientResponses);

        assertThat(responses.readValue("{\"value\":\"42\"}", Sample.class).value()).isEqualTo(42);
        assertThatThrownBy(() -> events.readValue("{\"value\":\"42\"}", Sample.class))
                .isInstanceOf(DatabindException.class);
    }

    @Test
    void whatAnApplicationsOwnAnnotationsWriteReadsBack() {
        Annotated written = new Annotated(Priority.HIGH, Level.SECOND, Instant.parse("2024-01-02T03:04:05Z"),
                LocalDate.of(2024, 1, 2));
        ObjectMapper mapper = CommunityJsonMappers.apply(JsonMapperScope.EVENTS, List.of());

        assertThat(mapper.readValue(mapper.writeValueAsBytes(written), Annotated.class)).isEqualTo(written);
    }

    /** A limit, not a wish: Jackson's number deserializers take no per-property permission to read a string. */
    @Test
    void aNumberAnnotatedToBeWrittenAsAStringIsRefusedOnRead() {
        ObjectMapper mapper = CommunityJsonMappers.apply(JsonMapperScope.EVENTS, List.of());
        byte[] written = mapper.writeValueAsBytes(new Quoted(12));

        assertThatThrownBy(() -> mapper.readValue(written, Quoted.class)).isInstanceOf(DatabindException.class);
    }

    @Test
    void anApplicationsOwnDeserializerKeepsItsNumbers() {
        JsonMapperCustomizer seconds = (scope, builder) -> builder.addModule(
                new SimpleModule().addDeserializer(Duration.class, new StdDeserializer<Duration>(Duration.class) {
                    @Override
                    public Duration deserialize(JsonParser parser, DeserializationContext context) {
                        return Duration.ofSeconds(parser.getLongValue());
                    }
                }));
        ObjectMapper mapper = CommunityJsonMappers.apply(JsonMapperScope.HTTP_REQUEST_DECODE, List.of(seconds));

        assertThat(mapper.readValue("12", Duration.class)).isEqualTo(Duration.ofSeconds(12));
    }

    private enum Coded {
        FIRST, OTHER;

        @JsonCreator
        static Coded of(String code) {
            return "first".equals(code) ? FIRST : OTHER;
        }
    }

    @JsonFormat(shape = JsonFormat.Shape.NUMBER)
    private enum Ordinal { ZERO, ONE }

    private record Numbered(@JsonFormat(shape = JsonFormat.Shape.NUMBER) Priority priority,
            @JsonFormat(shape = JsonFormat.Shape.NUMBER) boolean on,
            @JsonFormat(shape = JsonFormat.Shape.NUMBER) Boolean off,
            @JsonFormat(shape = JsonFormat.Shape.NUMBER) Instant at, Ordinal ordinal) {
    }

    private record Stamped(@JsonFormat(shape = JsonFormat.Shape.STRING) Instant at) {
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "1.5", "true"})
    void aNumberIsNotTurnedIntoTheTextOfAStringCreator(String json) {
        ObjectMapper mapper = CommunityJsonMappers.apply(JsonMapperScope.EVENTS, List.of());

        assertThatThrownBy(() -> mapper.readValue(json, Coded.class)).isInstanceOf(DatabindException.class);
        assertThat(mapper.readValue("\"first\"", Coded.class)).isEqualTo(Coded.FIRST);
    }

    @Test
    void whatAShapeOfNumberWritesReadsBack() {
        ObjectMapper mapper = CommunityJsonMappers.apply(JsonMapperScope.EVENTS, List.of());
        Numbered written = new Numbered(Priority.HIGH, true, Boolean.FALSE,
                Instant.parse("2024-01-02T03:04:05Z"), Ordinal.ONE);

        assertThat(mapper.readValue(mapper.writeValueAsBytes(written), Numbered.class)).isEqualTo(written);
        assertThat(mapper.readValue(mapper.writeValueAsBytes(Ordinal.ONE), Ordinal.class)).isEqualTo(Ordinal.ONE);
        assertThatThrownBy(() -> mapper.readValue("{\"on\":2}", Numbered.class))
                .isInstanceOf(DatabindException.class);
        assertThatThrownBy(() -> mapper.readValue("{\"priority\":7}", Numbered.class))
                .isInstanceOf(DatabindException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"at\":20000}", "{\"at\":\"20000\"}", "{\"at\":1.5}"})
    void aShapeOfStringDoesNotLetNumbersIn(String json) {
        ObjectMapper mapper = CommunityJsonMappers.apply(JsonMapperScope.EVENTS, List.of());

        assertThatThrownBy(() -> mapper.readValue(json, Stamped.class)).isInstanceOf(DatabindException.class);
    }

    /** The edges of what {@code float} and {@code double} hold exactly, against the exact value each holds. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anIntegerIsHeldExactlyOrRefused(boolean narrow) {
        int precision = narrow ? Float.PRECISION : Double.PRECISION;
        BigInteger largest = new BigDecimal(narrow ? Float.MAX_VALUE : Double.MAX_VALUE).toBigInteger();
        List<BigInteger> edges = new ArrayList<>(List.of(BigInteger.ZERO, BigInteger.ONE, largest,
                largest.add(BigInteger.ONE), largest.shiftLeft(1)));
        for (int bit = precision - 2; bit <= precision + 2; bit++) {
            BigInteger power = BigInteger.ONE.shiftLeft(bit);
            edges.addAll(List.of(power, power.add(BigInteger.ONE), power.subtract(BigInteger.ONE)));
        }
        for (BigInteger edge : edges) {
            for (BigInteger value : List.of(edge, edge.negate())) {
                double held = narrow ? value.floatValue() : value.doubleValue();
                boolean exact = Double.isFinite(held) && new BigDecimal(held).toBigInteger().equals(value);

                assertThat(NumberGuards.holds(value, narrow)).as("%s", value).isEqualTo(exact);
            }
        }
    }

    @Test
    void anApplicationsConvertingDeserializerIsLeftAlone() {
        JsonMapperCustomizer converting = (scope, builder) -> builder.addModule(new SimpleModule()
                .addDeserializer(Instant.class, new StdConvertingDeserializer<Instant>(
                        new StdConverter<Long, Instant>() {
                            @Override
                            public Instant convert(Long value) {
                                return Instant.ofEpochSecond(value);
                            }
                        }))
                .addDeserializer(LocalDate.class, new StdConvertingDeserializer<LocalDate>(
                        new StdConverter<Long, LocalDate>() {
                            @Override
                            public LocalDate convert(Long value) {
                                return LocalDate.ofEpochDay(value);
                            }
                        })));
        ObjectMapper mapper = CommunityJsonMappers.apply(JsonMapperScope.EVENTS, List.of(converting));

        assertThat(mapper.readValue("12", Instant.class)).isEqualTo(Instant.ofEpochSecond(12));
        assertThat(mapper.readValue("1", LocalDate.class)).isEqualTo(LocalDate.ofEpochDay(1));
    }

    @Test
    void anApplicationsOwnInstanceOfAJacksonDeserializerIsLeftAlone() {
        JsonMapperCustomizer dayFirst = (scope, builder) -> builder.addModule(new SimpleModule()
                .addDeserializer(LocalDate.class,
                        new LocalDateDeserializer(DateTimeFormatter.ofPattern("ddMMyyyy"))));
        ObjectMapper mapper = CommunityJsonMappers.apply(JsonMapperScope.EVENTS, List.of(dayFirst));

        assertThat(mapper.readValue("\"02012024\"", LocalDate.class)).isEqualTo(LocalDate.of(2024, 1, 2));
    }

    @Test
    void aTreeHoldsNoOverflowedNumber() {
        ObjectMapper mapper = CommunityJsonMappers.apply(JsonMapperScope.EVENTS, List.of());

        assertThatThrownBy(() -> mapper.readTree("{\"k\":[1e400]}")).isInstanceOf(DatabindException.class);
        assertThatThrownBy(() -> mapper.readValue("{\"k\":[1e400]}", JsonNode.class))
                .isInstanceOf(DatabindException.class);
        assertThat(mapper.readTree("{\"k\":\"Infinity\"}").get("k").asString()).isEqualTo("Infinity");
    }

    @Test
    void aPropertyWithItsOwnPatternKeepsReadingDigits() {
        ObjectMapper mapper = CommunityJsonMappers.apply(JsonMapperScope.HTTP_REQUEST_DECODE, List.of());

        Compact decoded = mapper.readValue("{\"at\":\"20240102030405+0000\"}", Compact.class);

        assertThat(decoded.at().toInstant()).isEqualTo(Instant.parse("2024-01-02T03:04:05Z"));
    }

    @Test
    void applicableCustomizerConfiguresTheBuilder() {
        JsonMapperCustomizer indent = new FeatureCustomizer(0, s -> true, SerializationFeature.INDENT_OUTPUT, true);

        byte[] out = CommunityJsonMappers.apply(JsonMapperScope.HTTP_RESPONSE_ENCODE, List.of(indent))
                .writeValueAsBytes(SAMPLE);

        // INDENT_OUTPUT introduces a newline; the bare default mapper produces a single compact line.
        assertThat(new String(out)).contains("\n");
    }

    @Test
    void customizersApplyInAscendingOrderSoLaterWins() {
        // Lower order runs first; the higher-order customizer observes and overrides it.
        JsonMapperCustomizer first = new FeatureCustomizer(10, s -> true, SerializationFeature.INDENT_OUTPUT, false);
        JsonMapperCustomizer second = new FeatureCustomizer(20, s -> true, SerializationFeature.INDENT_OUTPUT, true);

        // Pass them out of order to prove the helper sorts by order(), not list order.
        byte[] out = CommunityJsonMappers.apply(JsonMapperScope.EVENTS, List.of(second, first))
                .writeValueAsBytes(SAMPLE);

        assertThat(new String(out)).contains("\n");
    }

    @Test
    void invocationOrderFollowsOrderValue() {
        List<Integer> log = new ArrayList<>();
        JsonMapperCustomizer high = new RecordingCustomizer(30, log);
        JsonMapperCustomizer low = new RecordingCustomizer(5, log);
        JsonMapperCustomizer mid = new RecordingCustomizer(15, log);

        CommunityJsonMappers.apply(JsonMapperScope.EVENTS, List.of(high, low, mid));

        assertThat(log).containsExactly(5, 15, 30);
    }

    @Test
    void nonApplicableScopeKeepsTheKernelDefault() {
        // A customizer scoped only to HTTP_RESPONSE_ENCODE must not touch other scopes.
        JsonMapperCustomizer scoped = new FeatureCustomizer(
                0, s -> s == JsonMapperScope.HTTP_RESPONSE_ENCODE, SerializationFeature.INDENT_OUTPUT, true);

        byte[] untouched = CommunityJsonMappers.apply(JsonMapperScope.EVENTS, List.of(scoped))
                .writeValueAsBytes(SAMPLE);
        byte[] targeted = CommunityJsonMappers.apply(JsonMapperScope.HTTP_RESPONSE_ENCODE, List.of(scoped))
                .writeValueAsBytes(SAMPLE);

        assertThat(untouched).isEqualTo(new ObjectMapper().writeValueAsBytes(SAMPLE));
        assertThat(new String(targeted)).contains("\n");
    }

    private static final List<String> COERCION_INPUTS = List.of("12", "12.7", "20000", "1", "true", "\"12\"",
            "\"12.7\"", "\"1\"", "\"true\"", "\"20000\"", "\"\"", "\"  \"", "\"NaN\"", "[12.7]", "[\"12\"]",
            "[true]", "[1]", "[\"\"]", "[2024,1,2]", "200", "[200]", "1e400", "1e39", "16777217",
            "{\"k\":1,\"k\":2}", "\"2024-01-02T03:04:05\"", "\"2024-01-02T03:04:05Z\"", "[1e400]");

    private static final List<Class<?>> COERCION_TARGETS = List.of(int.class, Integer.class, long.class,
            BigInteger.class, BigDecimal.class, double.class, Double.class, AtomicInteger.class,
            AtomicBoolean.class, boolean.class, Boolean.class, String.class, char.class, Character.class,
            StringBuilder.class, CharSequence.class, Number.class, Priority.class, UUID.class, URI.class,
            OptionalInt.class, OptionalDouble.class, Instant.class, OffsetDateTime.class, ZonedDateTime.class,
            LocalDate.class, LocalDateTime.class, LocalTime.class, OffsetTime.class, Duration.class, Period.class,
            Year.class, YearMonth.class, MonthDay.class, Month.class, DayOfWeek.class, ZoneId.class,
            ZoneOffset.class, byte.class, Byte.class, float.class, Float.class, Object.class, Locale.class,
            byte[].class, int[].class, double[].class, float[].class, boolean[].class, String[].class);

    /** The decoded value as text, or that the document was refused. */
    private static String outcome(ObjectMapper mapper, String json, Class<?> target) {
        Object value;
        try {
            value = mapper.readValue(json, target);
        } catch (JacksonException _) {
            return "refused";
        }
        String text = Arrays.deepToString(new Object[] {value});
        // Arrays of primitives and the two types without value equality.
        return switch (value) {
            case int[] a -> Arrays.toString(a);
            case double[] a -> Arrays.toString(a);
            case float[] a -> Arrays.toString(a);
            case boolean[] a -> Arrays.toString(a);
            case byte[] a -> Arrays.toString(a);
            case null, default -> text;
        };
    }

    private enum Priority { LOW, HIGH }

    private enum Level {
        FIRST, SECOND;

        @JsonValue
        int code() {
            return ordinal() + 10;
        }
    }

    private record Annotated(Priority priority, Level level,
            @JsonFormat(shape = JsonFormat.Shape.NUMBER) Instant at,
            @JsonFormat(shape = JsonFormat.Shape.ARRAY) LocalDate on) {
    }

    private record Quoted(@JsonFormat(shape = JsonFormat.Shape.STRING) int value) {
    }

    private record Compact(@JsonFormat(pattern = "yyyyMMddHHmmssZ") OffsetDateTime at) {
    }

    /** MIGRATION.md, "restore the Jackson conversions". */
    private static final class LenientBinding implements JsonMapperCustomizer {
        @Override
        public void customize(JsonMapperScope scope, JsonMapper.Builder builder) {
            builder.disable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .disable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                    .enable(MapperFeature.ALLOW_COERCION_OF_SCALARS);
            for (LogicalType type : LogicalType.values()) {
                builder.withCoercionConfig(type, config -> {
                    for (CoercionInputShape shape : CoercionInputShape.values()) {
                        config.setCoercion(shape, null);
                    }
                });
            }
        }
    }

    /** MIGRATION.md, "a remote service that sends numbers as strings". */
    private static final class LenientResponses implements JsonMapperCustomizer {
        @Override
        public boolean appliesTo(JsonMapperScope scope) {
            return scope == JsonMapperScope.HTTP_RESPONSE_DECODE;
        }

        @Override
        public void customize(JsonMapperScope scope, JsonMapper.Builder builder) {
            builder.enable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                    .withCoercionConfig(LogicalType.Integer,
                            config -> config.setCoercion(CoercionInputShape.String, CoercionAction.TryConvert))
                    .withCoercionConfig(LogicalType.Float,
                            config -> config.setCoercion(CoercionInputShape.String, CoercionAction.TryConvert));
        }
    }

    // --- test doubles -----------------------------------------------------------------------

    private static final class FeatureCustomizer implements JsonMapperCustomizer {
        private final int order;
        private final java.util.function.Predicate<JsonMapperScope> applies;
        private final SerializationFeature feature;
        private final boolean enable;

        FeatureCustomizer(int order, java.util.function.Predicate<JsonMapperScope> applies,
                          SerializationFeature feature, boolean enable) {
            this.order = order;
            this.applies = applies;
            this.feature = feature;
            this.enable = enable;
        }

        @Override
        public boolean appliesTo(JsonMapperScope scope) {
            return applies.test(scope);
        }

        @Override
        public void customize(JsonMapperScope scope, JsonMapper.Builder builder) {
            builder.configure(feature, enable);
        }

        @Override
        public int order() {
            return order;
        }
    }

    private static final class RecordingCustomizer implements JsonMapperCustomizer {
        private final int order;
        private final List<Integer> log;

        RecordingCustomizer(int order, List<Integer> log) {
            this.order = order;
            this.log = log;
        }

        @Override
        public void customize(JsonMapperScope scope, JsonMapper.Builder builder) {
            log.add(order);
        }

        @Override
        public int order() {
            return order;
        }
    }
}
