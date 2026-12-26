<p align="center">

<br />

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="./docs/assets/streamarr-lockup-on-dark.svg">
  <img src="./docs/assets/streamarr-lockup-on-light.svg" width="425" alt="Streamarr logo">
</picture>

<br />
<br />
<br />

<a href="https://github.com/streamarr/streamarr-server/blob/main/LICENSE">
<img alt="GPL 3.0 License" src="https://img.shields.io/badge/license-GPL--3.0-orange.svg"/>
</a>

<a href="https://github.com/streamarr/streamarr-server/commit/0d33b22cf3dbb7efef179d48c1d9163698a5062e">
<img alt="Streamarr since 2022" src="https://img.shields.io/badge/since-2022-blue"/>
</a>

<a href="https://sonarcloud.io/summary/new_code?id=streamarr_streamarr-server">
<img alt="Code Coverage" src="https://sonarcloud.io/api/project_badges/measure?project=streamarr_streamarr-server&metric=coverage"/>
</a>

<a href="https://sonarcloud.io/summary/new_code?id=streamarr_streamarr-server">
<img alt="Security Rating" src="https://sonarcloud.io/api/project_badges/measure?project=streamarr_streamarr-server&metric=security_rating"/>
</a>

</p>

# Streamarr

Streamarr is an open-source media server that organizes your personal video library and streams it to your devices. It scans your folders and matches movies and TV series with metadata from TMDB. Clients use GraphQL to browse the library, start playback, and fetch each profile’s Continue Watching list.

Streamarr can play compatible files directly or stream them over HLS. For HLS, the transcode worker can copy the original video or encode it as H.264, HEVC, or AV1, depending on what your device supports.

**Status: Active development.** Breaking API changes are possible during development.

## Getting Started

Before your first scan, [organize your movies and TV series](docs/organizing-media.md).
The guide shows the recommended folder layout, other supported filenames, and how to troubleshoot unmatched files.

See [Developer Setup](docs/dev-setup.adoc) for prerequisites, build instructions, and local development workflow.
Read [Password login](docs/password-login.md) before setting up the first ServerAdmin or upgrading an existing server.

## Architecture

See [Architecture Overview](docs/architecture.adoc) for how the system is structured, and [Architecture Decision Records](https://github.com/streamarr/streamarr-adr) for key design rationale.
Playback and media probing require the [standalone transcode worker](https://github.com/streamarr/streamarr-transcode-worker).
The [library watcher](https://github.com/streamarr/streamarr-library-watcher) watches the library folders and reports each changed or deleted file to the server through NATS.
See [Distributed Transcoding](docs/distributed-transcoding.adoc) for Docker Compose and Kubernetes deployments using the checked-in `worker-image.env` pin.
Live library-administration changes use GraphQL subscriptions over a WebSocket on `/graphql`; a reverse proxy must pass WebSocket upgrades. See [GraphQL Subscriptions](docs/graphql-subscriptions.adoc).

Every cursor list accepts at most 500 rows in `first` or `last`; use the returned cursors to request additional pages.

### TLS

Terminate TLS at a reverse proxy or ingress and let it reach the server over plain HTTP.
Set `SERVER_REQUEST_HEADER_FORWARDED_STRATEGY` to `WEB_SERVER` or `FRAMEWORK` behind a trusted proxy so the server sees the original scheme and host.
With `FRAMEWORK`, a proxy that sends only the RFC 7239 `Forwarded` header also needs `SERVER_REQUEST_HEADER_FORWARDED_NAMING=rfc-7239`, because `FRAMEWORK` reads only the `X-Forwarded-*` headers by default.
On a plain HTTP connection the server hands stored segment files to the kernel to send, without copying them through the JVM.
Spring Boot's `server.ssl.*` properties still work when the server must terminate TLS itself; segments are then encrypted in the JVM and that saving is lost.

## Contributing

See [Contributing](CONTRIBUTING.adoc) for the development process, commit conventions, and code style.

## Attribution

<img src="https://www.themoviedb.org/assets/2/v4/logos/v2/blue_short-8e7b30f73a4020692ccca9c88bafe5dcb6f8a62a4c6bc55cd9ba82bb2cd95f6c.svg" width="300" alt="TMDB logo">

This product uses the [TMDB API](https://www.themoviedb.org/) but is not endorsed or certified by TMDB.
