/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.tck.contract.json;

import eu.exeris.kernel.spi.memory.LoanedBuffer;
import eu.exeris.kernel.spi.memory.MemoryAllocator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.lang.foreign.MemorySegment;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * TCK: a JSON body or payload binding refuses a value of the wrong JSON type instead of converting it,
 * and reads back everything its own encoder writes (ADR-052 amendment A1).
 *
 * <p>Bound through one of three subclasses, each supplying its codec pair and saying how a refusal is
 * reported: {@code AbstractJsonRequestBodyStrictBindingTck},
 * {@code AbstractJsonResponseBodyStrictBindingTck} and
 * {@code AbstractJsonEventPayloadStrictBindingTck}. A binding for another format runs none of them.
 *
 * <p>The accepted cases pin what stays legal: an integer into a wider or decimal type, ISO-8601 strings,
 * UUIDs and enum names into their types, an integer into {@code Year} and {@code Month}, and the strings
 * {@code "NaN"}, {@code "Infinity"} and {@code "-Infinity"} into a floating-point type, which are how
 * those values are written. {@link #readsWhatReleased013CodecsWrote()} pins the wire form of the 0.13.x
 * codecs, for stored events and older peers.
 *
 * <p>The codecs under test are the ones the driver wires by default, not ones assembled for the test.
 *
 * @since 1.0
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class AbstractJsonStrictBindingTck {

    private MemoryAllocator allocator;

    /**
     * Creates the contract; subclasses supply the codec pair.
     */
    protected AbstractJsonStrictBindingTck() {
        // Written out so that it can carry a comment.
        super();
    }

    /**
     * Encodes {@code value} with the encoder under test.
     *
     * @param value the value to write; never {@code null}
     * @return the bytes written
     */
    protected abstract byte[] encode(Object value);

    /**
     * Decodes {@code body} with the decoder under test.
     *
     * @param body   a JSON document, never empty
     * @param target the type to bind
     * @return the decoded value
     */
    protected abstract Object decode(byte[] body, Class<?> target);

    /**
     * Asserts that {@code refusal} is the failure the decoder's contract documents.
     *
     * @param refusal what {@link #decode} threw
     * @param target  the type that was asked for
     * @param body    the refused document
     */
    protected abstract void assertRefusal(Throwable refusal, Class<?> target, byte[] body);

    /**
     * The allocator backing the body buffers. The TCK closes it after all cases.
     *
     * @return the allocator; never {@code null}
     */
    protected abstract MemoryAllocator createAllocator();

    /**
     * The allocator of this run, for a subclass building its contexts.
     *
     * @return the allocator returned by {@link #createAllocator()}
     */
    protected final MemoryAllocator allocator() {
        return allocator;
    }

    /**
     * Copies {@code bytes} into a buffer of {@link #allocator()}, which the caller closes.
     *
     * @param bytes the body
     * @return the filled buffer
     */
    protected final LoanedBuffer bufferOf(byte[] bytes) {
        LoanedBuffer buffer = allocator.allocateNetwork(bytes.length);
        MemorySegment.copy(MemorySegment.ofArray(bytes), 0L, buffer.segment(), 0L, bytes.length);
        buffer.setSize(bytes.length);
        return buffer;
    }

    /**
     * The bytes of a buffer an encoder returned; the buffer is closed.
     *
     * @param buffer the encoded body; closed by this call
     * @return its content
     */
    protected static final byte[] drain(LoanedBuffer buffer) {
        try (buffer) {
            byte[] bytes = new byte[Math.toIntExact(buffer.size())];
            MemorySegment.copy(buffer.segment(), 0L, MemorySegment.ofArray(bytes), 0L, buffer.size());
            return bytes;
        }
    }

    @BeforeAll
    void allocatorSetup() {
        allocator = createAllocator();
    }

    @AfterAll
    void allocatorTeardown() {
        if (allocator != null) {
            allocator.close();
        }
    }

    /** An enum target. */
    public enum Colour { RED, GREEN }

    /** Integral targets, primitive and boxed. */
    public record Integrals(int i, Integer boxedInt, long l, Long boxedLong, short s, Short boxedShort,
            byte b, Byte boxedByte, BigInteger big, AtomicInteger atomicInt, AtomicLong atomicLong,
            OptionalInt optionalInt, OptionalLong optionalLong) {
    }

    /** Floating-point, decimal and open numeric targets. */
    public record Decimals(double d, Double boxedDouble, float f, Float boxedFloat, BigDecimal decimal,
            Number number, OptionalDouble optionalDouble) {
    }

    /** Boolean targets. */
    public record Flags(boolean flag, Boolean boxedFlag, AtomicBoolean atomicFlag) {
    }

    /** Text and string-backed targets. */
    public record Texts(String text, char c, Character boxedChar, StringBuilder builder, CharSequence sequence,
            URI uri, UUID uuid) {
    }

    /** Enum targets. */
    public record Enums(Colour colour, Month month, DayOfWeek day) {
    }

    /** Every {@code java.time} value type a body can carry. */
    public record Temporals(Instant instant, OffsetDateTime offsetDateTime, ZonedDateTime zonedDateTime,
            LocalDate localDate, LocalDateTime localDateTime, LocalTime localTime, OffsetTime offsetTime,
            Duration duration, Period period, Year year, YearMonth yearMonth, MonthDay monthDay,
            ZoneId zoneId, ZoneOffset zoneOffset) {
    }

    /** A record component inside another record. */
    public record Inner(int quantity, Instant at, String note) {
    }

    /** Nested values, collections, arrays, maps and reference types. */
    public record Containers(Inner inner, List<Inner> items, List<Integer> numbers, Set<Long> ids,
            List<String> names, Integer[] boxed, int[] ints, long[] longs, double[] doubles, float[] floats,
            boolean[] flags, String[] strings, Map<String, Integer> counts, Map<String, Instant> times,
            Optional<LocalDate> due, AtomicReference<Integer> reference) {
    }

    private static final List<String> TEMPORAL_COMPONENTS = List.of("instant", "offsetDateTime",
            "zonedDateTime", "localDate", "localDateTime", "localTime", "offsetTime", "duration", "period",
            "year", "yearMonth", "monthDay", "zoneId", "zoneOffset");

    private static void add(List<Arguments> cases, Class<?> target, List<String> components, String... values) {
        for (String component : components) {
            for (String value : values) {
                cases.add(Arguments.of(target, "{\"" + component + "\":" + value + "}"));
            }
        }
    }

    static Stream<Arguments> refused() {
        List<Arguments> cases = new ArrayList<>();
        List<String> integrals = List.of("i", "boxedInt", "l", "boxedLong", "s", "boxedShort", "b", "boxedByte",
                "big", "atomicInt", "atomicLong", "optionalInt", "optionalLong");
        add(cases, Integrals.class, integrals,
                "12.7", "1.0", "1e1", "\"73\"", "true", "\"\"", "\"  \"");
        List<String> decimals = List.of("d", "boxedDouble", "f", "boxedFloat", "decimal", "number",
                "optionalDouble");
        add(cases, Decimals.class, decimals, "\"73.5\"", "true", "\"\"", "\"  \"");
        add(cases, Decimals.class, List.of("decimal", "number"), "\"NaN\"", "\"Infinity\"");
        add(cases, Flags.class, List.of("flag", "boxedFlag", "atomicFlag"),
                "1", "0", "1.5", "\"true\"", "\"\"", "\"  \"");
        add(cases, Texts.class, List.of("text", "c", "boxedChar", "builder", "sequence", "uri"),
                "73519", "73519.25", "true");
        add(cases, Texts.class, List.of("uuid"), "73519", "true", "\"\"");
        add(cases, Enums.class, List.of("colour", "day"), "1", "\"1\"", "1.5", "true", "\"\"");
        add(cases, Enums.class, List.of("month"), "\"1\"", "1.5", "true", "\"\"");
        add(cases, Temporals.class, TEMPORAL_COMPONENTS,
                "20000.25", "true", "\"\"", "\"  \"", "[2024,1,2]", "[1]");
        add(cases, Temporals.class, TEMPORAL_COMPONENTS.stream().filter(name -> !"year".equals(name)).toList(),
                "20000");
        add(cases, Temporals.class, List.of("instant", "offsetDateTime", "zonedDateTime"),
                "\"20000\"", "\"20000.25\"", "\"-20000\"", "\" 20000 \"");
        nested(cases);
        return cases.stream();
    }

    private static void nested(List<Arguments> cases) {
        Class<?> target = Containers.class;
        add(cases, target, List.of("inner"), "{\"quantity\":12.7}", "{\"quantity\":\"73\"}",
                "{\"at\":20000}", "{\"note\":73519}", "\"\"");
        add(cases, target, List.of("items"), "[{\"quantity\":12.7}]", "[{\"at\":\"20000\"}]", "[\"\"]", "\"\"");
        add(cases, target, List.of("numbers", "boxed", "ints", "longs"), "[12.7]", "[\"73\"]", "[true]", "\"\"");
        add(cases, target, List.of("numbers", "boxed"), "[\"\"]");
        add(cases, target, List.of("ids"), "[12.7]", "[\"73\"]", "\"\"");
        add(cases, target, List.of("names", "strings"), "[73519]", "[73519.25]", "[true]", "\"\"");
        add(cases, target, List.of("doubles", "floats"),
                "[\"73.5\"]", "[true]", "\"\"", "\"  \"");
        add(cases, target, List.of("flags"), "[1]", "[\"true\"]", "\"\"");
        add(cases, target, List.of("counts"), "{\"k\":12.7}", "{\"k\":\"73\"}", "\"\"");
        add(cases, target, List.of("times"), "{\"k\":20000}", "{\"k\":\"20000\"}", "\"\"");
        add(cases, target, List.of("due"), "20000", "[2024,1,2]");
        add(cases, target, List.of("reference"), "12.7", "\"73\"", "\"\"");
    }

    @ParameterizedTest(name = "refuses {0}: {1}")
    @MethodSource("refused")
    void refuses(Class<?> target, String json) {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);

        Throwable refusal = catchThrowable(() -> decode(body, target));

        assertThat(refusal).as("decoding %s into %s", json, target.getSimpleName()).isNotNull();
        assertRefusal(refusal, target, body);
    }

    static Stream<Arguments> accepted() {
        return Stream.of(
                Arguments.of(Integrals.class, "{\"i\":1,\"boxedInt\":2,\"l\":3,\"boxedLong\":4,\"s\":5,"
                        + "\"boxedShort\":6,\"b\":7,\"boxedByte\":8,\"big\":9,\"atomicInt\":10,"
                        + "\"atomicLong\":11,\"optionalInt\":12,\"optionalLong\":13}"),
                Arguments.of(Decimals.class, "{\"d\":1,\"boxedDouble\":2.5,\"f\":3,\"boxedFloat\":4.5,"
                        + "\"decimal\":5,\"number\":6.5,\"optionalDouble\":7}"),
                Arguments.of(Flags.class, "{\"flag\":true,\"boxedFlag\":false,\"atomicFlag\":true}"),
                Arguments.of(Texts.class, "{\"text\":\"12.7\",\"c\":\"x\",\"boxedChar\":\"y\","
                        + "\"builder\":\"\",\"sequence\":\"true\",\"uri\":\"/a\","
                        + "\"uuid\":\"123e4567-e89b-12d3-a456-426614174000\"}"),
                Arguments.of(Enums.class, "{\"colour\":\"GREEN\",\"month\":\"MARCH\",\"day\":\"MONDAY\"}"),
                Arguments.of(Enums.class, "{\"month\":3}"),
                Arguments.of(Temporals.class, "{\"year\":2024}"),
                Arguments.of(Decimals.class, "{\"d\":\"NaN\",\"boxedDouble\":\"Infinity\",\"f\":\"-Infinity\","
                        + "\"boxedFloat\":\"NaN\",\"optionalDouble\":\"NaN\"}"),
                Arguments.of(Containers.class, "{\"inner\":{\"quantity\":1,\"at\":\"2024-01-02T03:04:05Z\","
                        + "\"note\":\"\"},\"numbers\":[1,null],\"ids\":[2],\"names\":[\"\"],\"ints\":[3],"
                        + "\"doubles\":[1,2.5],\"floats\":[],\"flags\":[true],\"counts\":{\"k\":4},"
                        + "\"due\":\"2024-01-02\",\"reference\":5}"),
                Arguments.of(Containers.class, "{\"inner\":null,\"numbers\":null,\"due\":null,"
                        + "\"somethingElse\":12.7}"));
    }

    @ParameterizedTest(name = "accepts {0}: {1}")
    @MethodSource("accepted")
    void accepts(Class<?> target, String json) {
        assertThat(decode(json.getBytes(StandardCharsets.UTF_8), target)).isInstanceOf(target);
    }

    @ParameterizedTest(name = "ISO-8601 {0}")
    @MethodSource("isoValues")
    void readsIsoStrings(String component, String text, Object expected) {
        byte[] body = ("{\"" + component + "\":\"" + text + "\"}").getBytes(StandardCharsets.UTF_8);

        Temporals decoded = (Temporals) decode(body, Temporals.class);

        assertThat(decoded).extracting(component).isEqualTo(expected);
    }

    static Stream<Arguments> isoValues() {
        return Stream.of(
                Arguments.of("instant", "2024-01-02T03:04:05Z", Instant.parse("2024-01-02T03:04:05Z")),
                Arguments.of("offsetDateTime", "2024-01-02T03:04:05Z",
                        OffsetDateTime.parse("2024-01-02T03:04:05Z")),
                Arguments.of("zonedDateTime", "2024-01-02T03:04:05Z",
                        ZonedDateTime.parse("2024-01-02T03:04:05Z")),
                Arguments.of("localDate", "2024-01-02", LocalDate.parse("2024-01-02")),
                Arguments.of("localDateTime", "2024-01-02T03:04:05", LocalDateTime.parse("2024-01-02T03:04:05")),
                Arguments.of("localTime", "03:04:05", LocalTime.parse("03:04:05")),
                Arguments.of("offsetTime", "03:04:05+01:00", OffsetTime.parse("03:04:05+01:00")),
                Arguments.of("duration", "PT12S", Duration.ofSeconds(12)),
                Arguments.of("period", "P1D", Period.ofDays(1)),
                Arguments.of("year", "2024", Year.of(2024)),
                Arguments.of("yearMonth", "2024-01", YearMonth.of(2024, 1)),
                Arguments.of("monthDay", "--01-02", MonthDay.of(1, 2)),
                Arguments.of("zoneId", "Europe/Warsaw", ZoneId.of("Europe/Warsaw")),
                Arguments.of("zoneOffset", "+01:00", ZoneOffset.ofHours(1)));
    }

    /** Every value type whose written form is not obvious. Instants are UTC: an offset is not preserved. */
    public record Everything(Instant instant, OffsetDateTime offsetDateTime, ZonedDateTime zonedDateTime,
            LocalDate localDate, LocalDateTime localDateTime, LocalTime localTime, OffsetTime offsetTime,
            Duration duration, Period period, Year year, YearMonth yearMonth, MonthDay monthDay, Month month,
            DayOfWeek day, ZoneId zoneId, ZoneOffset zoneOffset, double notANumber, Double infinite,
            float negativeInfinite, double[] doubles, float[] floats, BigDecimal decimal, BigInteger big,
            Colour colour, char letter, char[] letters, byte[] bytes, UUID uuid, URI uri,
            OptionalInt optionalInt, Optional<Instant> optionalInstant, Map<Instant, Integer> byInstant,
            Map<Colour, Year> byColour, Map<Integer, Month> byNumber, List<Inner> items, Inner absent) {
    }

    private static Everything everything() {
        Instant instant = Instant.parse("2024-01-02T03:04:05.123456789Z");
        return new Everything(instant, instant.atOffset(ZoneOffset.UTC), instant.atZone(ZoneOffset.UTC),
                LocalDate.of(2024, 1, 2), LocalDateTime.of(2024, 1, 2, 3, 4), LocalTime.of(3, 4),
                OffsetTime.of(3, 4, 0, 0, ZoneOffset.ofHours(1)), Duration.ofMillis(-1500), Period.ofDays(3),
                Year.of(2024), YearMonth.of(2024, 1), MonthDay.of(1, 2), Month.MARCH, DayOfWeek.FRIDAY,
                ZoneId.of("Europe/Warsaw"), ZoneOffset.ofHours(1), Double.NaN, Double.POSITIVE_INFINITY,
                Float.NEGATIVE_INFINITY, new double[] {Double.NaN, 1.5}, new float[] {Float.POSITIVE_INFINITY},
                new BigDecimal("12345678901234567890.0987654321"), BigInteger.TWO.pow(80), Colour.GREEN, 'x',
                new char[] {'a', 'b'}, new byte[] {1, 2, 3}, new UUID(1L, 2L), URI.create("/a/b"),
                OptionalInt.of(7), Optional.of(instant), Map.of(instant, 1), Map.of(Colour.RED, Year.of(1999)),
                Map.of(5, Month.MAY), List.of(new Inner(1, instant, "n"), new Inner(2, null, "")), null);
    }

    private static void assertSameValues(Object actual, Object expected) {
        assertThat(actual).usingRecursiveComparison()
                // NaN is a value that has to survive, so doubles compare by their bits.
                .withComparatorForType(Double::compare, Double.class)
                .withComparatorForType(Float::compare, Float.class)
                .withComparatorForType((a, b) -> a.toInstant().compareTo(b.toInstant()), OffsetDateTime.class)
                .withComparatorForType((a, b) -> a.toInstant().compareTo(b.toInstant()), ZonedDateTime.class)
                .isEqualTo(expected);
    }

    @Test
    void readsWhatItsOwnEncoderWrites() {
        Everything written = everything();

        assertSameValues(decode(encode(written), Everything.class), written);
    }

    /** A document as the 0.13.x codecs wrote it, with Jackson 3 defaults. */
    public record Released013(Instant i, OffsetDateTime o, ZonedDateTime z, LocalDate ld, LocalDateTime ldt,
            LocalTime lt, OffsetTime ot, Duration d, Period p, Year y, YearMonth ym, MonthDay md, Month m,
            DayOfWeek dw, ZoneId zi, ZoneOffset zo, double nan, double inf, double[] da, BigDecimal bd,
            Colour c, char ch, OptionalInt oi, Optional<Instant> op, Map<Instant, Integer> mk,
            Map<Integer, Year> mik, byte[] bytes, char[] chars) {
    }

    @Test
    void readsWhatReleased013CodecsWrote() {
        String wire = """
                {"i":"2024-01-02T03:04:05.123456789Z","o":"2024-01-02T03:04:05+01:00",\
                "z":"2024-01-02T03:04:05+01:00","ld":"2024-01-02","ldt":"2024-01-02T03:04:00","lt":"03:04:00",\
                "ot":"03:04+01:00","d":"PT-1.5S","p":"P3D","y":2024,"ym":"2024-01","md":"--01-02","m":3,\
                "dw":"FRIDAY","zi":"Europe/Warsaw","zo":"+01:00","nan":"NaN","inf":"Infinity","da":["NaN"],\
                "bd":1E+20,"c":"RED","ch":"x","oi":null,"op":null,"mk":{"1970-01-01T00:00:00Z":1},\
                "mik":{"1":2000},"bytes":"","chars":"a"}""";
        OffsetDateTime offset = OffsetDateTime.parse("2024-01-02T03:04:05+01:00");

        Object decoded = decode(wire.getBytes(StandardCharsets.UTF_8), Released013.class);

        assertSameValues(decoded, new Released013(Instant.parse("2024-01-02T03:04:05.123456789Z"), offset,
                offset.toZonedDateTime(), LocalDate.of(2024, 1, 2), LocalDateTime.of(2024, 1, 2, 3, 4),
                LocalTime.of(3, 4), OffsetTime.of(3, 4, 0, 0, ZoneOffset.ofHours(1)), Duration.ofMillis(-1500),
                Period.ofDays(3), Year.of(2024), YearMonth.of(2024, 1), MonthDay.of(1, 2), Month.MARCH,
                DayOfWeek.FRIDAY, ZoneId.of("Europe/Warsaw"), ZoneOffset.ofHours(1), Double.NaN,
                Double.POSITIVE_INFINITY, new double[] {Double.NaN}, new BigDecimal("1E+20"), Colour.RED, 'x',
                OptionalInt.empty(), Optional.empty(), Map.of(Instant.EPOCH, 1), Map.of(1, Year.of(2000)),
                new byte[0], new char[] {'a'}));
    }
}
