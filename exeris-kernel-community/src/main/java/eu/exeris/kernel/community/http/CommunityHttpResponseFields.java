/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.community.http;

import eu.exeris.kernel.core.http.HttpFieldOctets;
import eu.exeris.kernel.spi.http.HttpResponse;
import eu.exeris.kernel.spi.memory.LoanedBuffer;

import java.util.concurrent.atomic.AtomicBoolean;

/** The check both exchanges make on a response's header fields before they take the response. */
final class CommunityHttpResponseFields {

    private CommunityHttpResponseFields() {
    }

    /**
     * Refuses, for either protocol, a response carrying a header field that cannot be written. The
     * refusal reaches the caller of {@code respond} before anything is sent and leaves the exchange
     * unanswered, so another response can still be given. The refused response's body is released.
     *
     * @param response  the response an exchange has just claimed
     * @param responded the exchange's respond-once claim, given back on refusal
     * @throws IllegalArgumentException if {@link HttpFieldOctets} refuses a name or a value
     */
    // CloseResource: the body is closed only when the response is refused; otherwise the writer owns it.
    @SuppressWarnings("PMD.CloseResource")
    /* default */ static void requireWritable(HttpResponse response, AtomicBoolean responded) {
        try {
            HttpFieldOctets.requireFields(response.headers());
        } catch (IllegalArgumentException refused) {
            responded.set(false);
            LoanedBuffer body = response.body();
            if (body != null) {
                body.close();
            }
            throw refused;
        }
    }
}
