package com.streamarr.server.services.streaming.remote;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.awaitExposedWorker;
import static com.streamarr.server.fixtures.RemoteWorkerFixtures.serverConfigurationBuilder;
import static com.streamarr.server.services.streaming.remote.LiveWorkerConnectionRegistryFixture.registered;
import static com.streamarr.server.services.streaming.remote.protocol.ProtoUuid.toProto;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.services.streaming.remote.protocol.WorkerIdentityMetadata;
import com.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.MediaSourceRef;
import com.streamarr.transcode.v1.TranscodeWorkerServiceGrpc;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.VariantSpec;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerRegistration;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.ConnectException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("IntegrationTest")
@DisplayName("Loopback Worker Session Integration Tests")
class LoopbackWorkerSessionIT {

  private static final UUID WORKER_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
  private static final UUID SOURCE_ID = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");

  @Test
  @DisplayName("Should release startup resources when the worker listener fails to bind")
  void shouldReleaseStartupResourcesWhenWorkerListenerFailsToBind() throws Exception {
    try (var occupied = new ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))) {
      var listeners = serverConfigurationBuilder().port(occupied.getLocalPort()).build();
      var server = new WorkerSessionServer(listeners);
      try (var sessions =
          WorkerSessions.builder()
              .stillRegistered(_ -> true)
              .eventPublisher(new CapturingEventPublisher())
              .configuration(listeners)
              .listener(server)
              .segmentStore(new FakeSegmentStore())
              .meterRegistry(new SimpleMeterRegistry())
              .build()) {
        assertThatThrownBy(sessions::start).isInstanceOf(IOException.class);
        assertThatThrownBy(server::port).isInstanceOf(IllegalStateException.class);
        occupied.close();

        sessions.start();

        assertThat(server.port()).isPositive();
      }
    }
  }

  @Test
  @DisplayName("Should accept a plaintext worker when connecting through loopback")
  void shouldAcceptPlaintextWorkerWhenConnectingThroughLoopback() throws Exception {
    var listeners = serverConfigurationBuilder().build();
    var server = new WorkerSessionServer(listeners);
    try (var sessions =
        WorkerSessions.builder()
            .stillRegistered(_ -> true)
            .eventPublisher(new CapturingEventPublisher())
            .configuration(listeners)
            .listener(server)
            .segmentStore(new FakeSegmentStore())
            .meterRegistry(new SimpleMeterRegistry())
            .build()) {
      sessions.start();
      var channel = plaintextChannel(server.port());
      try {
        var accepted = register(sessions, channel).get(5, TimeUnit.SECONDS);

        assertThat(server.port()).isPositive();
        assertThat(accepted.hasSessionAccepted()).isTrue();
        assertThat(sessions.availableSlots(SOURCE_ID)).isEqualTo(1);
      } finally {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  @DisplayName("Should replace the old session and abandon its jobs when a worker id reconnects")
  void shouldReplaceOldSessionAndAbandonItsJobsWhenWorkerIdReconnects() throws Exception {
    var listeners = serverConfigurationBuilder().build();
    var server = new WorkerSessionServer(listeners);
    try (var sessions =
        WorkerSessions.builder()
            .stillRegistered(_ -> true)
            .eventPublisher(new CapturingEventPublisher())
            .configuration(listeners)
            .listener(server)
            .segmentStore(new FakeSegmentStore())
            .meterRegistry(new SimpleMeterRegistry())
            .build()) {
      sessions.start();
      var plaintext = plaintextChannel(server.port());
      var replacementChannel = plaintextChannel(server.port());
      try {
        var firstChannel = plaintext;
        var disconnected = new CompletableFuture<Void>();
        var first = register(sessions, firstChannel, disconnected).get(5, TimeUnit.SECONDS);
        var streamId = UUID.randomUUID();
        var job =
            VariantJob.newBuilder()
                .setStreamSessionId(toProto(streamId))
                .setJobId(toProto(UUID.randomUUID()))
                .setJobAttemptId(toProto(UUID.randomUUID()))
                .setSource(MediaSourceRef.newBuilder().setSourceNamespaceId(toProto(SOURCE_ID)))
                .setVariant(VariantSpec.newBuilder().setVariantLabel("720p"))
                .build();
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
        assertThat(sessions.isRunning(reg(streamId), "720p")).isTrue();

        var replacement = register(sessions, replacementChannel).get(5, TimeUnit.SECONDS);

        assertThat(replacement.getSessionAccepted().getWorkerSessionId())
            .isNotEqualTo(first.getSessionAccepted().getWorkerSessionId());
        assertThatThrownBy(() -> disconnected.get(5, TimeUnit.SECONDS))
            .rootCause()
            .isInstanceOfSatisfying(
                StatusRuntimeException.class,
                failure ->
                    assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.ABORTED));
        assertThat(sessions.isRunning(reg(streamId), "720p")).isFalse();
        assertThat(sessions.availableSlots(SOURCE_ID)).isEqualTo(1);
        firstChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        assertThat(sessions.dispatch(registered(job), Optional.empty())).isPresent();
      } finally {
        plaintext.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        replacementChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  @Test
  @DisplayName("Should be unreachable through non-loopback addresses when plaintext is enabled")
  void shouldBeUnreachableThroughNonLoopbackAddressesWhenPlaintextIsEnabled() throws Exception {
    var addresses =
        NetworkInterface.networkInterfaces()
            .flatMap(NetworkInterface::inetAddresses)
            .filter(address -> address instanceof Inet4Address && !address.isLoopbackAddress())
            .toList();
    assertThat(addresses).as("This network test needs a non-loopback interface").isNotEmpty();
    var listeners = serverConfigurationBuilder().build();
    var server = new WorkerSessionServer(listeners);
    try (var sessions =
        WorkerSessions.builder()
            .stillRegistered(_ -> true)
            .eventPublisher(new CapturingEventPublisher())
            .configuration(listeners)
            .listener(server)
            .segmentStore(new FakeSegmentStore())
            .meterRegistry(new SimpleMeterRegistry())
            .build()) {
      sessions.start();
      for (var address : addresses) {
        try (var socket = new Socket()) {
          var destination = new InetSocketAddress(address, server.port());
          assertThatThrownBy(() -> socket.connect(destination, 1000))
              .isInstanceOf(ConnectException.class);
        }
      }
    }
  }

  @Test
  @DisplayName(
      "Should accept a worker through a network interface when its bind address is explicit")
  void shouldAcceptWorkerThroughNetworkInterfaceWhenItsBindAddressIsExplicit() throws Exception {
    var addresses =
        NetworkInterface.networkInterfaces()
            .flatMap(NetworkInterface::inetAddresses)
            .filter(address -> address instanceof Inet4Address && !address.isLoopbackAddress())
            .toList();
    assertThat(addresses).as("This network test needs a non-loopback interface").isNotEmpty();
    var address = addresses.getFirst();
    var configuration = serverConfigurationBuilder().address(address.getHostAddress()).build();
    var server = new WorkerSessionServer(configuration);
    try (var sessions =
        WorkerSessions.builder()
            .stillRegistered(_ -> true)
            .eventPublisher(new CapturingEventPublisher())
            .configuration(configuration)
            .listener(server)
            .segmentStore(new FakeSegmentStore())
            .meterRegistry(new SimpleMeterRegistry())
            .build()) {
      sessions.start();
      var headers = new Metadata();
      headers.put(WorkerIdentityMetadata.WORKER_ID, WORKER_ID.toString());
      var channel =
          NettyChannelBuilder.forAddress(address.getHostAddress(), server.port())
              .usePlaintext()
              .intercept(MetadataUtils.newAttachHeadersInterceptor(headers))
              .build();
      try {
        var accepted = register(sessions, channel).get(5, TimeUnit.SECONDS);

        assertThat(accepted.hasSessionAccepted()).isTrue();
        assertThat(sessions.availableSlots(SOURCE_ID)).isEqualTo(1);
      } finally {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"not-a-worker-id"})
  @DisplayName("Should reject missing or malformed identity when connecting through loopback")
  void shouldRejectMissingOrMalformedIdentityWhenConnectingThroughLoopback(String claimedIdentity)
      throws Exception {
    var listeners = serverConfigurationBuilder().build();
    var server = new WorkerSessionServer(listeners);
    try (var sessions =
        WorkerSessions.builder()
            .stillRegistered(_ -> true)
            .eventPublisher(new CapturingEventPublisher())
            .configuration(listeners)
            .listener(server)
            .segmentStore(new FakeSegmentStore())
            .meterRegistry(new SimpleMeterRegistry())
            .build()) {
      sessions.start();
      var channel = plaintextChannel(server.port(), Optional.ofNullable(claimedIdentity));
      try {
        var response = register(sessions, channel);

        assertThatThrownBy(() -> response.get(5, TimeUnit.SECONDS))
            .rootCause()
            .isInstanceOfSatisfying(
                StatusRuntimeException.class,
                failure ->
                    assertThat(failure.getStatus().getCode())
                        .isEqualTo(Status.Code.UNAUTHENTICATED));
        assertThat(sessions.availableSlots(SOURCE_ID)).isZero();
      } finally {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
      }
    }
  }

  private ManagedChannel plaintextChannel(int port) {
    return plaintextChannel(port, Optional.of(WORKER_ID.toString()));
  }

  private ManagedChannel plaintextChannel(int port, Optional<String> claimedIdentity) {
    var headers = new Metadata();
    claimedIdentity.ifPresent(value -> headers.put(WorkerIdentityMetadata.WORKER_ID, value));
    return NettyChannelBuilder.forAddress("127.0.0.1", port)
        .usePlaintext()
        .intercept(MetadataUtils.newAttachHeadersInterceptor(headers))
        .build();
  }

  private CompletableFuture<EstablishWorkerSessionResponse> register(
      WorkerSessions sessions, ManagedChannel channel) {
    return register(sessions, channel, new CompletableFuture<>());
  }

  // An accepted worker's first response completes once the sessions expose the worker.
  private CompletableFuture<EstablishWorkerSessionResponse> register(
      WorkerSessions sessions, ManagedChannel channel, CompletableFuture<Void> disconnected) {
    var response = new CompletableFuture<EstablishWorkerSessionResponse>();
    var requests =
        TranscodeWorkerServiceGrpc.newStub(channel)
            .establishWorkerSession(
                new StreamObserver<>() {
                  @Override
                  public void onNext(EstablishWorkerSessionResponse value) {
                    response.complete(value);
                  }

                  @Override
                  public void onError(Throwable failure) {
                    response.completeExceptionally(failure);
                    disconnected.completeExceptionally(failure);
                  }

                  @Override
                  public void onCompleted() {
                    disconnected.complete(null);
                  }
                });
    requests.onNext(
        EstablishWorkerSessionRequest.newBuilder()
            .setRegistration(
                WorkerRegistration.newBuilder()
                    .setWorker(
                        WorkerIdentity.newBuilder()
                            .setWorkerId(toProto(WORKER_ID))
                            .setBootId(toProto(UUID.randomUUID())))
                    .setCapabilities(
                        WorkerCapabilities.newBuilder().addSourceNamespaceIds(toProto(SOURCE_ID)))
                    .setAvailableSlots(1))
            .build());
    return response.thenApply(first -> {
      if (first.hasSessionAccepted()) {
        awaitExposedWorker(sessions, SOURCE_ID, WORKER_ID);
      }

      return first;
    });
  }
}
