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
 * Emitted when {@code CommunityJsonEventPayloadCodec.decode} cannot bind a domain-event payload, a
 * refused value type included (ADR-046, ADR-052 amendment A1). The codec throws to its caller; this event
 * is what remains when the caller is a handler whose failure nobody receives, as under
 * {@code EventBus.publish}.
 *
 * <p><b>Secret-safe.</b> Carries the target class, the content-type, the event-type name and the failing
 * exception's class name — never the payload bytes, a field value or the failure message.
 *
 * @implNote {@link #emit} commits in two phases, so the timed interval never straddles a blocking
 *           operation on the emitting thread.
 */
@Name("eu.exeris.kernel.events.CommunityEventPayloadDecodeFailed")
@Label("Community Event Payload Decode Failed")
@Category({"Exeris Kernel", "Events"})
@Description("Emitted when the Community JSON event-payload codec cannot bind a payload. Carries the "
        + "target type, content type, event-type name and the failing exception class — never payload "
        + "bytes or field values (secret-safe).")
@StackTrace(false)
public final class CommunityEventPayloadDecodeFailedEvent extends Event {

    @Label("Target Type")
    @Description("Class the payload was to be decoded into")
    /* default */ String targetType;

    @Label("Content Type")
    @Description("Wire content type from the codec context (e.g. application/json)")
    /* default */ String contentType;

    @Label("Event Type")
    @Description("Event-type name from the codec context; blank when not supplied")
    /* default */ String eventType;

    @Label("Failure Class")
    @Description("Class name of the binding exception; no message is recorded (secret-safe)")
    /* default */ String failureClass;

    /** Constructed by {@link #emit} and, reflectively, by the JFR runtime, with every field unset. */
    public CommunityEventPayloadDecodeFailedEvent() {
        // Written out so that it can carry a comment.
        super();
    }

    /**
     * Commits this event; a no-op when it is disabled.
     *
     * @param targetType  class name the payload was to be decoded into
     * @param contentType content type; recorded as empty when {@code null}
     * @param eventType   event-type name; recorded as empty when {@code null}
     * @param failure     the binding exception; only its class name is recorded
     */
    public static void emit(String targetType, String contentType, String eventType, Throwable failure) {
        CommunityEventPayloadDecodeFailedEvent event = new CommunityEventPayloadDecodeFailedEvent();
        if (!event.isEnabled()) {
            return;
        }
        event.begin();
        event.targetType = targetType;
        event.contentType = contentType == null ? "" : contentType;
        event.eventType = eventType == null ? "" : eventType;
        event.failureClass = failure == null ? "" : failure.getClass().getName();
        event.commit();
    }
}
