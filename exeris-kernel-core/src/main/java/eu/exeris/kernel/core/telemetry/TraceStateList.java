/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.core.telemetry;

import eu.exeris.kernel.spi.telemetry.TraceContext;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Turns the {@code tracestate} fields of one message into the single list a context carries.
 *
 * <p>The list is all or nothing as to its grammar: a member outside it, or a key that appears twice,
 * yields {@code ""}. A list that only exceeds the size limits of {@link TraceContext} loses whole
 * members, those over 128 characters first and then from the end.
 *
 * <p><b>Allocation:</b> allocates (working collections and the joined string)
 * <p><b>Thread confinement:</b> any thread
 */
final class TraceStateList {

    private static final int LARGE_MEMBER_CHARS = 128;

    private final List<String> members = new ArrayList<>();
    private final Set<String> keys = new HashSet<>();

    private TraceStateList() {
    }

    /* default */ static String normalise(List<String> fields) {
        if (fields == null || fields.isEmpty()) {
            return "";
        }
        TraceStateList list = new TraceStateList();
        for (String field : fields) {
            if (field == null || !list.addField(field)) {
                return "";
            }
        }
        return list.join();
    }

    /** Appends the members of one field; {@code false} condemns the whole list. */
    private boolean addField(String field) {
        int start = 0;
        while (start <= field.length()) {
            int comma = field.indexOf(',', start);
            int end = comma < 0 ? field.length() : comma;
            if (!addMember(trim(field, start, end))) {
                return false;
            }
            start = end + 1;
        }
        return true;
    }

    // An empty member is skipped, not refused.
    private boolean addMember(String member) {
        if (member.isEmpty()) {
            return true;
        }
        int equals = member.indexOf('=');
        if (equals < 0
                || !TraceStateGrammar.isKey(member, equals)
                || !TraceStateGrammar.isValue(member, equals + 1)
                || !keys.add(member.substring(0, equals))) {
            return false;
        }
        members.add(member);
        return true;
    }

    // Spaces and tabs only: any other whitespace belongs to the member and fails its grammar.
    private static String trim(String field, int start, int end) {
        int from = start;
        int until = end;
        while (from < until && isOptionalWhitespace(field.charAt(from))) {
            from++;
        }
        while (until > from && isOptionalWhitespace(field.charAt(until - 1))) {
            until--;
        }
        return field.substring(from, until);
    }

    private static boolean isOptionalWhitespace(char character) {
        return character == ' ' || character == '\t';
    }

    private String join() {
        Budget budget = new Budget(members);
        boolean[] dropped = new boolean[members.size()];
        // Large members are given up before any other; both passes work from the end.
        budget.drop(dropped, LARGE_MEMBER_CHARS);
        budget.drop(dropped, 0);
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < members.size(); i++) {
            if (!dropped[i]) {
                if (!joined.isEmpty()) {
                    joined.append(',');
                }
                joined.append(members.get(i));
            }
        }
        return joined.toString();
    }

    /** The count and joined length of the members still kept. */
    private static final class Budget {

        private final List<String> members;
        private int count;
        private long chars;

        private Budget(List<String> members) {
            this.members = members;
            this.count = members.size();
            this.chars = Math.max(0, members.size() - 1);
            for (String member : members) {
                this.chars += member.length();
            }
        }

        /** Drops members longer than {@code longerThan}, last first, while over a limit. */
        private void drop(boolean[] dropped, int longerThan) {
            for (int i = members.size() - 1; i >= 0 && isOverLimit(); i--) {
                int length = members.get(i).length();
                if (!dropped[i] && length > longerThan) {
                    dropped[i] = true;
                    count--;
                    // A separator leaves with the member unless it was the only one.
                    chars -= count > 0 ? length + 1 : length;
                }
            }
        }

        private boolean isOverLimit() {
            return count > TraceContext.MAX_TRACE_STATE_MEMBERS || chars > TraceContext.MAX_TRACE_STATE_CHARS;
        }
    }
}
