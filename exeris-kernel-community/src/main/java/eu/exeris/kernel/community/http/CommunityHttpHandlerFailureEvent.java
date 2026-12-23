/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * JFR event emitted when an exception leaves a request handler or a stream handler, over HTTP/1.1 or
 * HTTP/2.
 *
 * <p>The client of a request handler sees at most an empty {@code 500}, and the client of a stream
 * handler a stream that stops, so this event and the log record written beside it are what tell a
 * handler failure apart from a {@code 500} the handler answered itself or a stream that ended.
 *
 * <p><b>What it carries.</b> The route is the method and the request path without its query string
 * and with control characters replaced by {@code ?}.
 * The exception is named by its class only: a message is caller-influenced text, and it belongs to
 * the log record that carries the stack trace. No header value is recorded.
 *
 * <p><b>Single-phase commit</b>, on the thread that ran the handler.
 *
 * @since 1.0
 */
@Name("eu.exeris.kernel.http.HandlerFailure")
@Label("HTTP Handler Failure")
@Description("An exception left a request handler or a stream handler")
@Category({"Exeris Kernel", "HTTP"})
@StackTrace(false)
public final class CommunityHttpHandlerFailureEvent extends Event {

    private static final EventType EVENT_TYPE =
            EventType.getEventType(CommunityHttpHandlerFailureEvent.class);

    /** The failed request's method, as its wire token. */
    @Label("Method")
    public String method;

    /** The failed request's path, without the query string. */
    @Label("Path")
    public String path;

    /** The protocol version of the request. */
    @Label("Protocol")
    public String protocol;

    /** The class name of the exception that left the handler. */
    @Label("Exception Class")
    public String exceptionClass;

    /** Whether the handler had given a response before it threw, so that no {@code 500} was sent. */
    @Label("Already Responded")
    public boolean alreadyResponded;

    /**
     * Constructed by {@link #emit} once the event type is confirmed enabled, and reflectively by the
     * JFR runtime when the type is registered.
     */
    public CommunityHttpHandlerFailureEvent() {
        // Declared, not added: the implicit no-arg constructor, written out so it can carry a comment.
        super();
    }

    /**
     * Records one handler failure.
     *
     * @param method           the request method name
     * @param path             the request path without its query string
     * @param protocol         the protocol version of the request
     * @param failure          the exception that left the handler
     * @param alreadyResponded whether a response had been given before the exception
     */
    public static void emit(String method, String path, String protocol, Throwable failure,
                            boolean alreadyResponded) {
        if (!EVENT_TYPE.isEnabled()) {
            return;
        }
        CommunityHttpHandlerFailureEvent event = new CommunityHttpHandlerFailureEvent();
        event.method = method;
        event.path = path;
        event.protocol = protocol;
        event.exceptionClass = failure.getClass().getName();
        event.alreadyResponded = alreadyResponded;
        event.commit();
    }
}
