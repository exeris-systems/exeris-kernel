/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.events.jfr;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * Emitted when {@code JdbcEventStreamAppender.append} fails for a non-conflict reason (driver
 * timeout, connection lost, an integrity violation that is no lost race, etc.) before the
 * appender wraps the cause as an {@code EventEngineException} (ADR-049). Gives operators a
 * post-mortem trail the per-call exception does not — the sibling of
 * {@code FlowSnapshotSaveFailedEvent} (JFR-091).
 *
 * <p><b>Secret-safe.</b> Carries only the stream type qualifier, the SQLSTATE, and the failing
 * exception's class name — never the payload bytes or the failure message (which could echo payload
 * content). {@code @StackTrace(false)}, guarded by {@link Event#isEnabled()}.
 *
 * @since 0.10
 * @implNote {@link #emit} commits in two phases — {@link Event#begin()}, then only local field
 *           assignment, then {@link Event#commit()} — so the timed interval never straddles a
 *           blocking operation on the emitting thread.
 */
@Name("eu.exeris.kernel.events.EventLogAppendFailed")
@Label("Event-Log Append Failed")
@Category({"Exeris Kernel", "Events"})
@Description("Emitted when JdbcEventStreamAppender.append fails for a non-conflict reason (driver "
        + "error, an integrity violation that is no lost race, or an interrupt between attempts). "
        + "Carries stream type, SQLSTATE, "
        + "and the failing exception class — never payload bytes or the failure message (secret-safe).")
@StackTrace(false)
public final class EventLogAppendFailedEvent extends Event {

    @Label("Engine Name")
    @Description("Human-readable engine name from EventEngineConfig.engineName()")
    /* default */ String engineName;

    @Label("Stream Type")
    @Description("StreamId.streamType() of the target stream — a type qualifier, never payload content")
    /* default */ String streamType;

    @Label("SQL State")
    @Description("First SQLSTATE found on the cause chain, or UNKNOWN when none carries one")
    /* default */ String sqlState;

    @Label("Failure Class")
    @Description("Class name of the failing exception; no message is recorded (secret-safe)")
    /* default */ String failureClass;

    /**
     * Constructed by {@link #emit} — and, reflectively, by the JFR runtime when this event type
     * is registered — with every field left unset; {@code emit} assigns them and commits only if
     * the recording has this event type enabled.
     */
    public EventLogAppendFailedEvent() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    /**
     * Commits this event, recording the engine name, stream type, SQLSTATE, and the failing
     * exception's class name.
     *
     * <p>A no-op when the event is disabled.
     *
     * @param engineName human-readable engine name from {@code EventEngineConfig.engineName()}
     * @param streamType the target stream's type qualifier
     * @param sqlState   SQLSTATE extracted from the failure's cause chain; recorded as empty
     *                   when {@code null}
     * @param failure    the failure that aborted the append; only its class name is recorded,
     *                   never {@link Throwable#getMessage()}
     */
    public static void emit(String engineName, String streamType, String sqlState, Throwable failure) {
        EventLogAppendFailedEvent event = new EventLogAppendFailedEvent();
        if (!event.isEnabled()) {
            return;
        }
        event.begin();
        event.engineName = engineName;
        event.streamType = streamType;
        event.sqlState = sqlState == null ? "" : sqlState;
        // Class name only — never failure.getMessage(), which may echo payload field values.
        event.failureClass = failure == null ? "" : failure.getClass().getName();
        event.commit();
    }
}
