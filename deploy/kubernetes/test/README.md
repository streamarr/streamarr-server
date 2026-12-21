# Worker mesh validation

This test creates a disposable kind cluster. It uses a separate kubeconfig and deletes its cluster
and fixture image on exit. Existing clusters and the current Kubernetes context remain unchanged.

The fixture runs the real `WorkerSessionServer`. Scripted workers first isolate the transport
authorization checks. `STREAMARR_WORKER_IMAGE` is required for the standalone Spring worker and
real media execution. Missing image configuration fails before creating any resources.
The image must already be present in the local Docker daemon. This test never publishes
an image.

The test proves:

- Before mesh policy is applied, both a different ServiceAccount and an unmeshed Pod can register
  and complete a probe.
- After policy is applied, the dedicated worker ServiceAccount can register and complete a probe.
- Another meshed ServiceAccount receives gRPC `PERMISSION_DENIED`.
- An unmeshed client using the authorized ServiceAccount cannot bypass mTLS through either the
  headless `streamarr-worker-sessions` Service or the direct Pod IP.
- Ordinary HTTP remains accessible both through the Service and directly through the Pod IP.
- Existing HTTP authorization and namespace-wide strict mTLS policies remain effective.

The server HTTP endpoints are test fixtures, not a full Spring server. The chart contract tests in
`test_chart.py` separately verify the server's Actuator probe paths and ports.

Use Java 25, Docker, Python 3, and kubectl. Download official
[kind 0.33.0](https://github.com/kubernetes-sigs/kind/releases/tag/v0.33.0),
[Istio 1.31.0](https://github.com/istio/istio/releases/tag/1.31.0) and
[Helm 4.3.3](https://github.com/helm/helm/releases/tag/v4.3.3) binaries into a temporary directory.
Verify them against the release checksum files. The test pins Kubernetes 1.36.4 and the Java fixture
image by digest. Kubernetes 1.36 is supported by this Istio release.

Pass the worker image by a local tag. kind cannot load an image that has only a digest, and the
worker Pod never pulls. Use a verified local image during draft validation. For the final cutover,
pull the published digest from `worker-image.env` and tag that exact image. The `&&` keeps an
earlier run's tag out of the test when the pull or the tag fails:

```sh
pin=$(sed -n 's/^STREAMARR_WORKER_IMAGE=//p' worker-image.env)
docker pull "$pin" &&
  docker tag "$pin" streamarr-transcode-worker:mesh-test &&
  STREAMARR_WORKER_IMAGE=streamarr-transcode-worker:mesh-test \
  KIND_BIN=/absolute/temporary/path/kind \
  ISTIOCTL_BIN=/absolute/temporary/path/istioctl \
  HELM_BIN=/absolute/temporary/path/helm \
  bash deploy/kubernetes/test/run-mesh-validation.sh
```

The chart keeps the published digest. The harness renders the Helm chart with `helm template` and the supplied worker image.
It runs one server Pod from the chart's server Deployment, with the fixture in place of the server.
It always deploys one worker using the chart's normal command,
environment, security context, and Actuator probes. It replaces the library volume with a read-only
copy of the repository's Big Buck Bunny fixture.
It adds a test-only health Service so that the meshed client can check Actuator through Istio's
service discovery while namespace-wide strict mTLS is active.

After the scripted clients have disconnected, the image phase verifies:

- Both worker Actuator health groups report `UP` after the session is accepted.
- The worker probes the fixture as MP4 with H.264 video at 320 × 180.
- A full transcode uploads an fMP4 initialization segment and its first media segment through the
  real server upload endpoint. FFprobe checks the H.264 video dimensions and AAC audio of the two
  together. FFmpeg decodes them with errors treated as fatal.
- The wrong ServiceAccount and unmeshed Service and Pod IP connections remain denied while the
  real worker is connected.

The script prints the temporary evidence directory. It contains the baseline and protected client outputs,
the exact policies taken from the Helm chart, and the server and proxy logs. It
also retains the local image identity, worker logs, uploaded segment, and decode results. Cleanup
removes the disposable fixture image but leaves the supplied worker image intact.

The policy follows Istio's
[port-level peer authentication](https://istio.io/latest/docs/reference/config/security/peer_authentication/)
and [authenticated workload principals](https://istio.io/latest/docs/concepts/security/).
Port 9090 requires strict mTLS and denies principals other than the worker ServiceAccount.
Other ports inherit their existing authentication and authorization policies.

# Nightly Kubernetes suite

Use an isolated, disposable Linux amd64 runner with Docker's **classic image store**.
Prepare it before any pulls, builds, tags or cluster startup. This is a kind test prerequisite only.
Fresh [Docker Engine 29 installs](https://docs.docker.com/engine/storage/containerd/) default to the containerd store.
For the server, worker and watcher, kind 0.33.0 [saves the tagged images](https://github.com/kubernetes-sigs/kind/blob/v0.33.0/pkg/cmd/kind/load/docker-image/docker-image.go)
and [imports all platforms](https://github.com/kubernetes-sigs/kind/blob/v0.33.0/pkg/cluster/nodeutils/util.go).
An index with only the local platform cached can leave that import missing content.

Start with a prepared runner or provision a fresh disposable VM following the
[hosted setup](../../../.github/actions/pack-build/action.yml).
Its [helper](../../../.github/actions/pack-build/use-classic-image-store.sh) edits the daemon configuration
and restarts Docker. Switching stores hides existing images and containers.
**Never run the helper on a shared or production host.** Check the runner read-only with Bash and jq.
If this check fails, stop and use a prepared runner.

```bash
status=$(docker info --format '{{json .DriverStatus}}') &&
  jq -e 'type == "array" and (tostring | contains("io.containerd.snapshotter") | not)' \
    <<< "$status" >/dev/null || {
      echo "Use a runner with the classic Docker image store" >&2
      false
    }
```

For a stable deployment pair, follow the [Helm release checks](../../../docs/distributed-transcoding.adoc#_kubernetes)
and run `check_helm_release kind` before preparing the local tags.

The workflow reads [web-image.json](../../../web-image.json) from the same commit as the chart.
A stable release record is the complete Streamarr-web `images.json` with `webImage`, `webRevision`,
`serverRevision` and `serverManifest`. Use the Docker Hub index `streamarr/streamarr-web@sha256:…` for
`webImage`. The Linux amd64 runner uses the pinned amd64 tools for the full kind suite. The node
pulls the index directly through its container runtime. The suite checks both Linux platform
descriptors, the index and native manifest digests, the imported configuration and its revision
label. It deploys the index reference and runs the browser tests from the matching web commit.
A separate Linux arm64 runner checks the native image and revision and runs the web static serving
tests. The chart leaves the choice of architecture to Kubernetes.

Only the nightly selector accepts a record containing just `testWebRevision`. The workflow builds
that exact source as a local test image and imports it into the temporary node by digest.
A missing, malformed or mixed record fails. Replace the entire file with the published record
when moving to the first stable release. No repository variables or image publication are needed.

For a local development run, export the settings from the server checkout in Bash.
Skip this block for a release pair and keep the settings from `check_helm_release kind`.
Stop if selection fails. Use the same shell for the suite.

```bash
unset WEB_VALUES STREAMARR_WEB_IMAGE STREAMARR_TEST_WEB_IMAGE STREAMARR_WEB_REVISION STREAMARR_WEB_DIR
settings=$(python3 deploy/kubernetes/web-release.py --nightly) &&
  while IFS= read -r setting; do export "$setting"; done <<< "$settings" &&
  export STREAMARR_WEB_DIR=/absolute/path/to/streamarr-web || {
    echo "Cannot select the web client for the browser suite" >&2
    false
  }
```

Use a clean web checkout at `STREAMARR_WEB_REVISION`, Node 24, OpenSSL, Chromium and NSS tools.
In the web checkout run `npm ci --ignore-scripts`, `npm run build` and
`node_modules/.bin/playwright install --with-deps chromium`. For a fixture, load the local
image under `STREAMARR_TEST_WEB_IMAGE` with the matching revision label. For a release,
`STREAMARR_WEB_IMAGE` names the published digest.

The host must resolve `streamarr.localhost` to loopback. Choose an unused
`STREAMARR_GATEWAY_PORT` (default 18080). The suite generates a private test CA and an Istio
gateway TLS Secret. It exercises playback over HTTPS and WSS. After playback it stops all workers,
points every server instance at a fresh database and runs the matching web deployment suite
against the same origin. It checks health and discovery, API errors, reserved paths, CSP, setup,
renewal, subscription delivery, Origin and CSRF rejection and device pairing. While the web service
is scaled to zero it checks that only the web app is unavailable. After recovery it checks the policy
against the release build. The private client directory holds the CA key, kubeconfig and client state
and is deleted on exit.

For the non-browser HTTP run leave all web variables unset.

`run-nightly-suite.sh` installs the chart on a disposable kind cluster with three server instances,
two standalone workers, the library watcher and the NATS subchart. The harness runs one PostgreSQL Pod
and a TMDB stub as fixtures. `nightly-values.yaml` holds the chart values, and the script adds the images.
The PostgreSQL Pod allows 160 connections, and the values pass the same limit to the chart: its check
needs 128 for three server pods and the rolling update's new pod, and the rest covers a replaced pod
that still holds its pool. `test_chart.py` keeps the two limits equal. A Job writes the library with the worker image's FFmpeg: a ten-minute film
with two audio tracks and a text subtitle track. Every GraphQL and HLS request goes through the Istio
ingress gateway, which kind maps to a loopback port.

The `Nightly Kubernetes` workflow runs the suite every night and on demand. To run it locally, pass the
three images by local tags and the same tool binaries as the mesh validation. Replace the example
tags with those of the images you are checking.

```sh
STREAMARR_SERVER_IMAGE=streamarr-server:nightly \
  STREAMARR_WORKER_IMAGE=streamarr-transcode-worker:nightly \
  STREAMARR_LIBRARY_WATCHER_IMAGE=streamarr-library-watcher:nightly \
  KIND_BIN=/absolute/temporary/path/kind \
  ISTIOCTL_BIN=/absolute/temporary/path/istioctl \
  HELM_BIN=/absolute/temporary/path/helm \
  bash deploy/kubernetes/test/run-nightly-suite.sh
```

Both modes check these playback and mesh scenarios on one cluster:

1. A viewer plays. Its playback GraphQL requests and its stream requests carry one `ps`, and the gateway
   access log shows one upstream host for all of them.
2. Two viewers play through a rolling update with the same server image. They see only connection errors
   and empty HTTP 503 responses. After the update, each initialization segment matches the original byte
   for byte, no job attempt from before the update runs, and the workers run one FFmpeg process per viewer.
   Each viewer's active stream shows one running worker.
3. One viewer plays on each of the 3 server instances, so one of the 2 workers encodes for two of them.
   The suite deletes the Pod of one of those with no grace period. Its viewer keeps playing from another
   server instance.
4. A meshed client with the server ServiceAccount gets a NATS session. A client with the worker
   ServiceAccount gets the NATS greeting but no answer to its first command.
5. Once the Deployment is ready again, the viewer that moved plays one more segment and stops its player.
   It then switches audio and subtitle tracks, reports its timeline and stops playback.
   Its playback subscription goes through another server instance than its playback session, and the
   gateway access log proves it. The subscription delivers the audio switch. The subtitle switch keeps the
   stream session, activeStreams shows the reported position and state, and after the stop
   `playbackSession(id:)` returns no session.
6. In the same failure, the job attempts that the worker runs for the other server instances continue.
7. A file changes three times. The library shows the chapter of the last version.

The players retry a connection error or an empty HTTP 503 every second for up to 60 seconds. Any other
failure fails the suite. Each wait has a bound, and the suite repeats no scenario.

The script prints the evidence directory. It holds `results.txt` with each scenario's result and run
time, each viewer's requests, the gateway access log, the job attempts and every Pod's logs. The client's
tokens stay in a separate directory that the script deletes, and the saved logs omit playback tokens and signed decisions.
