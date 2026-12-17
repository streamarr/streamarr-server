package com.streamarr.server.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param url the NATS server that this server instance exchanges events with; without one, the
 *     instance runs alone
 */
@ConfigurationProperties(prefix = "nats")
public record NatsProperties(String url) {}
