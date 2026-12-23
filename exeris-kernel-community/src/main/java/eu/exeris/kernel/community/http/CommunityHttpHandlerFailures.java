/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.spi.exceptions.transport.TransportStreamClosedException;
import eu.exeris.kernel.spi.http.HttpRequest;

/**
 * Community: reports an exception that left a request handler, as one JFR event and one log record
 * with the stack trace. The route is the method and the path without its query string; no header is
 * read.
 *
 * <p>A closed-stream signal raised after the response was given is the response write finding the
 * peer gone, which is not a defect of the handler: it is recorded and not logged.
 */
/* default */ final class CommunityHttpHandlerFailures {

    private static final System.Logger LOG =
            System.getLogger(CommunityHttpHandlerFailures.class.getName());

    private CommunityHttpHandlerFailures() {
    }

    /**
     * Records one handler failure.
     *
     * @param request          the request whose handler threw
     * @param failure          the exception that left the handler
     * @param alreadyResponded whether a response had been given before the exception
     */
    /* default */ static void report(HttpRequest request, RuntimeException failure, boolean alreadyResponded) {
        String method = request.method().name();
        String path = withoutQuery(request.path());
        CommunityHttpHandlerFailureEvent.emit(
                method, path, request.version().name(), failure, alreadyResponded);
        boolean peerGone = alreadyResponded && failure instanceof TransportStreamClosedException;
        if (!peerGone && LOG.isLoggable(System.Logger.Level.WARNING)) {
            LOG.log(System.Logger.Level.WARNING,
                    "Community HTTP request handler failed: " + method + ' ' + path, failure);
        }
    }

    private static String withoutQuery(String target) {
        int query = target.indexOf('?');
        return query < 0 ? target : target.substring(0, query);
    }
}
