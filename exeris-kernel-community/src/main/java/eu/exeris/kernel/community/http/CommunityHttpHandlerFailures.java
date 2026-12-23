/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.spi.exceptions.http.StreamClosedException;
import eu.exeris.kernel.spi.exceptions.transport.TransportStreamClosedException;
import eu.exeris.kernel.spi.http.HttpRequest;

/**
 * Community: reports an exception that left a request handler or a stream handler, as one JFR event
 * and one log record with the stack trace. The route is the method and the path without its query
 * string, with control characters replaced, because the path is the client's text and a log record
 * is read line by line. No header is read.
 *
 * <p>A peer that ended the connection is not a defect of the handler. For a request handler that is a
 * closed-stream signal raised after the response was given: it is recorded and not logged. For a
 * stream handler it is a closed-stream signal raised once the stream has ended, which the stream
 * dispatcher recognises and does not report at all.
 */
/* default */ final class CommunityHttpHandlerFailures {

    private static final System.Logger LOG =
            System.getLogger(CommunityHttpHandlerFailures.class.getName());

    private static final int CAUSE_DEPTH = 4;

    private CommunityHttpHandlerFailures() {
    }

    /**
     * Records the failure of a request handler.
     *
     * @param request          the request whose handler threw
     * @param failure          the exception that left the handler
     * @param alreadyResponded whether a response had been given before the exception
     */
    /* default */ static void report(HttpRequest request, RuntimeException failure, boolean alreadyResponded) {
        boolean peerGone = alreadyResponded && failure instanceof TransportStreamClosedException;
        recordFailure(request, failure, alreadyResponded, !peerGone);
    }

    /**
     * Records the failure of a stream handler. The response head precedes the handler, so the event
     * always says a response had been given.
     *
     * @param request the request that opened the stream
     * @param failure the exception that left the stream handler
     */
    /* default */ static void reportStream(HttpRequest request, RuntimeException failure) {
        recordFailure(request, failure, true, true);
    }

    /**
     * Whether an exception says that a stream or its connection has ended, by the engine's signal or
     * the transport's, itself or as a near cause.
     *
     * @param failure the exception to examine
     * @return {@code true} if the closed-stream signal is in its cause chain
     */
    /* default */ static boolean isClosedSignal(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; depth < CAUSE_DEPTH && current != null; depth++) {
            if (current instanceof StreamClosedException || current instanceof TransportStreamClosedException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static void recordFailure(HttpRequest request, RuntimeException failure, boolean alreadyResponded,
                                      boolean log) {
        String method = request.method().name();
        String path = printablePath(request.path());
        CommunityHttpHandlerFailureEvent.emit(
                method, path, request.version().name(), failure, alreadyResponded);
        if (log && LOG.isLoggable(System.Logger.Level.WARNING)) {
            LOG.log(System.Logger.Level.WARNING,
                    "Community HTTP request handler failed: " + method + ' ' + path, failure);
        }
    }

    /** The path of a request target: no query string, each control character replaced by {@code ?}. */
    private static String printablePath(String target) {
        int query = target.indexOf('?');
        String path = query < 0 ? target : target.substring(0, query);
        char[] printable = path.toCharArray();
        for (int i = 0; i < printable.length; i++) {
            if (Character.isISOControl(printable[i])) {
                printable[i] = '?';
            }
        }
        return new String(printable);
    }

    /**
     * Carries a stream handler's exception up to the connection or stream task, which still has to
     * tear the stream down and must not log the exception a second time.
     */
    /* default */ static final class ReportedStreamFailureException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /* default */ ReportedStreamFailureException(RuntimeException failure) {
            super(null, failure, false, false);
        }
    }
}
