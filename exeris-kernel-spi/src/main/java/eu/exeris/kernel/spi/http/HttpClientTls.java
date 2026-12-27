/*
 * Copyright (C) 2025-2026 Exeris Systems.
 * SPDX-License-Identifier: Apache-2.0
 */
package eu.exeris.kernel.spi.http;

/**
 * SPI: what a client engine's owner requires of TLS on the engine's outbound connections, stated to
 * {@link HttpProvider#createClientEngine(HttpConfig, HttpClientTls)}.
 *
 * <p>The requirement belongs to one engine and covers every connection it opens, whatever peer a
 * request names. An owner whose peers differ creates one engine for each requirement.
 *
 * @since 1.0
 */
public enum HttpClientTls {

    /**
     * No requirement: the provider decides, as it does for
     * {@link HttpProvider#createClientEngine(HttpConfig)}.
     */
    UNSTATED,

    /**
     * Every request is carried without TLS, whatever the provider would otherwise decide.
     */
    PLAINTEXT,

    /**
     * Every request is carried over TLS that verifies the server, as
     * {@link HttpClientEngine#send(HttpRequest)} states. A request is never carried without TLS: an
     * engine that cannot verify is not created.
     */
    VERIFIED
}
