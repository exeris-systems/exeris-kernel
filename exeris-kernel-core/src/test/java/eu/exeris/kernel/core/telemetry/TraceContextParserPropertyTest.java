/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.telemetry;

import eu.exeris.kernel.spi.telemetry.TraceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The parser against its grammar: fixed cases on each side of every boundary, and generated input
 * compared with a regular-expression reading of the same rules.
 */
@DisplayName("TraceContextParser")
class TraceContextParserPropertyTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN_ID = "00f067aa0ba902b7";
    private static final String VALID = "00-" + TRACE_ID + "-" + SPAN_ID + "-01";

    private static final long SEED = 0x7AC3C0DEL;
    private static final int GENERATED_CASES = 20_000;

    @Test
    @DisplayName("no input throws, and every answer matches the grammar")
    void noInputThrowsAndMembersFollowTheGrammar() {
        Random random = new Random(SEED);
        int accepted = 0;
        int keptState = 0;
        int droppedState = 0;
        for (int i = 0; i < GENERATED_CASES; i++) {
            List<String> traceparent = generateTraceparents(random);
            List<String> tracestate = generateTraceStates(random);

            Optional<TraceContext> actual = TraceContextParser.parse(traceparent, tracestate);

            assertThat(actual)
                    .as("case %d: traceparent=%s tracestate=%s", i, traceparent, tracestate)
                    .isEqualTo(Reference.parse(traceparent, tracestate));
            if (actual.isPresent()) {
                accepted++;
                if (!actual.get().traceState().isEmpty()) {
                    keptState++;
                } else if (!tracestate.isEmpty()) {
                    droppedState++;
                }
            }
        }
        // The comparison says nothing about a branch the generator never reaches.
        assertThat(accepted).isGreaterThan(GENERATED_CASES / 10);
        assertThat(keptState).isGreaterThan(GENERATED_CASES / 50);
        assertThat(droppedState).isGreaterThan(GENERATED_CASES / 50);
    }

    @Test
    @DisplayName("arbitrary characters in either header never throw")
    void arbitraryCharactersNeverThrow() {
        Random random = new Random(SEED);
        for (int i = 0; i < GENERATED_CASES; i++) {
            String noise = arbitrary(random, random.nextInt(120));
            TraceContextParser.parse(List.of(noise), List.of(noise));
            TraceContextParser.parse(List.of(VALID), List.of(noise, noise));
            TraceContextParser.parse(List.of("cc" + VALID.substring(2) + "-" + noise), List.of());
        }
    }

    @Test
    @DisplayName("absent and null inputs are answered, not thrown")
    void absentAndNullInputs() {
        assertThat(TraceContextParser.parse(null, null)).isEmpty();
        assertThat(TraceContextParser.parse(List.of(), List.of())).isEmpty();
        assertThat(TraceContextParser.parse(Arrays.asList((String) null), null)).isEmpty();
        assertThat(TraceContextParser.parse(List.of(VALID), null)).isPresent();
        assertThat(state(Arrays.asList("a=1", null))).isEmpty();
    }

    @Test
    @DisplayName("a version 00 value yields the ids, the flags and no causation id")
    void readsTheFields() {
        TraceContext context = TraceContextParser.parse(List.of(VALID), List.of()).orElseThrow();

        assertThat(context).isEqualTo(new TraceContext(
                0x4bf92f3577b34da6L, 0xa3ce929d0e0e4736L, 0x00f067aa0ba902b7L, 1, "", 0, 0));
        assertThat(TraceContextParser.parse(List.of(VALID.substring(0, 53) + "fe"), List.of())
                .orElseThrow().traceFlags()).isEqualTo(0xfe);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "00",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-0",
            VALID + "-",
            VALID + "0",
            VALID + " ",
            " " + VALID,
            "ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "0-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-011",
            "0G-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "00_4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736_00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7_01",
            "00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00F067AA0BA902B7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-0A",
            "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",
            "cc-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01.more",
            "cc-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-\r",
            "cc-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-\n",
            "cc-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-\0"
    })
    @DisplayName("an invalid traceparent is ignored together with tracestate")
    void refusesInvalidTraceparent(String value) {
        assertThat(TraceContextParser.parse(List.of(value), List.of("a=1"))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "cc-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "cc-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-",
            "fe-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-what-comes-later",
            "00-00000000000000000000000000000001-00f067aa0ba902b7-01",
            "00-10000000000000000000000000000000-00f067aa0ba902b7-01"
    })
    @DisplayName("a later version is read from its first 55 characters")
    void acceptsValidTraceparent(String value) {
        assertThat(TraceContextParser.parse(List.of(value), List.of())).isPresent();
    }

    @Test
    @DisplayName("a repeated traceparent is ignored, identical or not")
    void refusesRepeatedTraceparent() {
        assertThat(TraceContextParser.parse(List.of(VALID, VALID), List.of("a=1"))).isEmpty();
    }

    @Test
    @DisplayName("members are trimmed, empty ones skipped, and several fields combined in order")
    void normalisesTheList() {
        assertThat(state(List.of(" a=1 ,\t, b= 2\t", "", " ,c=3"))).isEqualTo("a=1,b= 2,c=3");
    }

    @Test
    @DisplayName("each key rule holds on both sides of its limit")
    void keyGrammar() {
        accepted("a=1", "a0_-*/=1", "a".repeat(256) + "=1", "1@b=1", "a@b=1",
                "1".repeat(241) + "@b=1", "a@" + "b".repeat(14) + "=1");
        refused("=1", "1=1", "_=1", "A=1", "aB=1", "a.b=1", "a b=1", "a =1", "a".repeat(257) + "=1",
                "@b=1", "a@=1", "_@b=1", "a@1=1", "a@b@c=1", "a".repeat(242) + "@b=1",
                "a@" + "b".repeat(15) + "=1", "a@B=1", "a");
    }

    @Test
    @DisplayName("each value rule holds on both sides of its limit")
    void valueGrammar() {
        accepted("a=!", "a=~", "a= x", "a=@:;\"", "a=" + "v".repeat(256));
        refused("a=", "a= ", "a=" + "v".repeat(257), "a=b=c", "a=\u001f", "a=\u007f", "a=é",
                "a=x\ry", "a=x\ny", "a=x\0", "a=x\ty");
    }

    @Test
    @DisplayName("one bad member or a repeated key drops the whole list")
    void dropsTheWholeList() {
        assertThat(state(List.of("a=1,BAD,c=3"))).isEmpty();
        assertThat(state(List.of("a=1", "a=2"))).isEmpty();
        assertThat(state(List.of("a=1,a=1"))).isEmpty();
    }

    @Test
    @DisplayName("a bad member that truncation would have removed still drops the list")
    void validatesBeforeTruncating() {
        assertThat(state(List.of(members(32) + ",BAD"))).isEmpty();
        assertThat(state(List.of(members(32) + ",k0=again"))).isEmpty();
    }

    @Test
    @DisplayName("more than 32 members are cut from the end")
    void cutsToThirtyTwoMembers() {
        assertThat(state(List.of(members(32)))).isEqualTo(members(32));
        assertThat(state(List.of(members(40)))).isEqualTo(members(32));
    }

    @Test
    @DisplayName("over 32 members, a member over 128 characters goes before the last one")
    void cutsLargeMembersFirst() {
        String large = "big=" + "v".repeat(125);
        String notLarge = "mid=" + "v".repeat(124);

        assertThat(state(List.of(large + "," + members(32)))).isEqualTo(members(32));
        assertThat(state(List.of(notLarge + "," + members(32))))
                .isEqualTo(notLarge + "," + members(31));
    }

    @Test
    @DisplayName("over 512 characters, large members go first, last one first, then from the end")
    void cutsToFiveHundredAndTwelveCharacters() {
        String a = "a=" + "v".repeat(198);
        String b = "b=" + "v".repeat(198);
        String c = "c=" + "v".repeat(198);
        assertThat(state(List.of(a, "s=1", b, c, "t=2"))).isEqualTo(a + ",s=1," + b + ",t=2");

        String exact = "x=" + "v".repeat(254) + ",y=" + "v".repeat(253);
        assertThat(exact).hasSize(512);
        assertThat(state(List.of(exact))).isEqualTo(exact);
        assertThat(state(List.of(exact + "v"))).isEqualTo("x=" + "v".repeat(254));

        // No member is large: nothing but position decides.
        String[] small = IntStream.range(0, 6)
                .mapToObj(i -> "k" + i + "=" + "v".repeat(100))
                .toArray(String[]::new);
        assertThat(state(List.of(small))).isEqualTo(String.join(",", Arrays.copyOf(small, 4)));
    }

    @Test
    @DisplayName("a single member over 512 characters leaves an empty list")
    void cutsAMemberThatCannotFit() {
        assertThat(state(List.of("a".repeat(256) + "=" + "v".repeat(256)))).isEmpty();
    }

    private static void accepted(String... members) {
        for (String member : members) {
            assertThat(state(List.of(member))).as(member).isEqualTo(member);
        }
    }

    private static void refused(String... members) {
        for (String member : members) {
            assertThat(state(List.of("ok=1", member))).as(member).isEmpty();
        }
    }

    private static String state(List<String> fields) {
        return TraceContextParser.parse(List.of(VALID), fields).orElseThrow().traceState();
    }

    private static String members(int count) {
        return String.join(",", IntStream.range(0, count).mapToObj(i -> "k" + i + "=v").toList());
    }

    // ── Generators ───────────────────────────────────────────────────────────

    private static List<String> generateTraceparents(Random random) {
        int count = random.nextInt(20) == 0 ? random.nextInt(3) : 1;
        List<String> values = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String version = pick(random, "00", "00", "00", "01", "cc", "ff");
            String value = version + "-" + hexDigits(random, 32) + "-" + hexDigits(random, 16) + "-"
                    + hexDigits(random, 2);
            if (random.nextInt(6) == 0) {
                value += pick(random, "-", "-x", "x", "-\r", " ");
            }
            values.add(random.nextInt(4) == 0 ? mutate(random, value) : value);
        }
        return values;
    }

    private static String hexDigits(Random random, int length) {
        // All-zero ids are reserved, so they need their own share of the input.
        if (random.nextInt(12) == 0) {
            return "0".repeat(length);
        }
        StringBuilder digits = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            digits.append("0123456789abcdef".charAt(random.nextInt(16)));
        }
        return digits.toString();
    }

    private static List<String> generateTraceStates(Random random) {
        int fieldCount = random.nextInt(4);
        List<String> fields = new ArrayList<>(fieldCount);
        int serial = 0;
        for (int f = 0; f < fieldCount; f++) {
            StringBuilder field = new StringBuilder();
            int memberCount = random.nextInt(5) == 0 ? random.nextInt(40) : random.nextInt(6);
            for (int m = 0; m < memberCount; m++) {
                if (m > 0) {
                    field.append(',');
                }
                field.append(pick(random, "", "", " ", "\t"))
                        .append(generateMember(random, serial++))
                        .append(pick(random, "", "", " ", "\t"));
            }
            fields.add(random.nextInt(12) == 0 ? mutate(random, field.toString()) : field.toString());
        }
        return fields;
    }

    private static String generateMember(Random random, int serial) {
        if (random.nextInt(15) == 0) {
            return "";
        }
        String key = random.nextInt(30) == 0 ? "dup" : "k" + serial;
        if (random.nextInt(8) == 0) {
            key = serial + "t@" + pick(random, "sys", "s".repeat(14));
        }
        if (random.nextInt(40) == 0) {
            key += "x".repeat(240 + random.nextInt(20));
        }
        int valueLength = switch (random.nextInt(12)) {
            case 0 -> 110 + random.nextInt(40);
            case 1 -> 240 + random.nextInt(17);
            default -> 1 + random.nextInt(8);
        };
        return key + "=" + "v".repeat(valueLength);
    }

    private static String mutate(Random random, String value) {
        StringBuilder mutated = new StringBuilder(value);
        int at = random.nextInt(mutated.length() + 1);
        switch (random.nextInt(3)) {
            case 0 -> mutated.insert(at, arbitrary(random, 1));
            case 1 -> mutated.setLength(at);
            default -> {
                if (at < mutated.length()) {
                    mutated.replace(at, at + 1, arbitrary(random, 1));
                }
            }
        }
        return mutated.toString();
    }

    private static String arbitrary(Random random, int length) {
        String interesting = "-,=@ \t\r\n\0aAz09_*/~é\u007f\ud800";
        StringBuilder text = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            text.append(random.nextBoolean()
                    ? interesting.charAt(random.nextInt(interesting.length()))
                    : (char) random.nextInt(Character.MAX_VALUE + 1));
        }
        return text.toString();
    }

    private static String pick(Random random, String... choices) {
        return choices[random.nextInt(choices.length)];
    }

    // ── Reference reading of the grammar ─────────────────────────────────────

    private static final class Reference {
        private static final Pattern TRACEPARENT = Pattern.compile(
                "([0-9a-f]{2})-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})(-[^\r\n\0]*)?");
        private static final Pattern MEMBER = Pattern.compile(
                "([a-z][a-z0-9_*/-]{0,255}|[a-z0-9][a-z0-9_*/-]{0,240}@[a-z][a-z0-9_*/-]{0,13})"
                        + "=([ -+\\--<>-~]{1,256})");

        static Optional<TraceContext> parse(List<String> traceparent, List<String> tracestate) {
            if (traceparent.size() != 1) {
                return Optional.empty();
            }
            Matcher m = TRACEPARENT.matcher(traceparent.getFirst());
            if (!m.matches()
                    || "ff".equals(m.group(1))
                    || "00".equals(m.group(1)) && m.group(5) != null
                    || m.group(2).matches("0+")
                    || m.group(3).matches("0+")) {
                return Optional.empty();
            }
            return Optional.of(new TraceContext(
                    Long.parseUnsignedLong(m.group(2), 0, 16, 16),
                    Long.parseUnsignedLong(m.group(2), 16, 32, 16),
                    Long.parseUnsignedLong(m.group(3), 16),
                    Integer.parseInt(m.group(4), 16),
                    traceState(tracestate), 0, 0));
        }

        private static String traceState(List<String> fields) {
            List<String> members = new ArrayList<>();
            Set<String> keys = new HashSet<>();
            for (String raw : String.join(",", fields).split(",", -1)) {
                String member = raw.replaceAll("^[ \t]+|[ \t]+$", "");
                if (member.isEmpty()) {
                    continue;
                }
                Matcher m = MEMBER.matcher(member);
                if (!m.matches() || !keys.add(m.group(1))) {
                    return "";
                }
                members.add(member);
            }
            while (members.size() > 32 || String.join(",", members).length() > 512) {
                int victim = members.size() - 1;
                for (int i = members.size() - 1; i >= 0; i--) {
                    if (members.get(i).length() > 128) {
                        victim = i;
                        break;
                    }
                }
                members.remove(victim);
            }
            return String.join(",", members);
        }
    }
}
