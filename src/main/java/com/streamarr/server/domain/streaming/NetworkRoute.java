package com.streamarr.server.domain.streaming;

/**
 * How the client says it reached the server when it starts playback. The server takes its word, as
 * an IP address does not show the route (ADR 0104). A false claim grants no access.
 */
public enum NetworkRoute {
  /**
   * A private address (RFC 1918, link-local, or unique local fd00::/8 outside Tailscale's
   * fd7a:115c:a1e0::/48), a .local or .home.arpa name (RFC 8375), or local discovery. The stream
   * session never counts against the upload budget.
   */
  LOCAL_NETWORK,
  /**
   * Every other route: loopback, whose port a tunnel can forward, a public hostname, a tunnel,
   * carrier-grade NAT (100.64.0.0/10, which includes Tailscale), Tailscale's IPv6 prefix
   * fd7a:115c:a1e0::/48, or hairpin NAT through a public name.
   */
  INTERNET
}
