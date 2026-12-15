package com.streamarr.server.services.streaming.remote;

import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

/** The network listener that serves the worker sessions on the configured address. */
@Slf4j
public final class WorkerSessionServer implements WorkerSessions.Listener {

  private static final int PERMITTED_CLIENT_KEEPALIVE_SECONDS = 10;
  private final WorkerSessionServerConfiguration configuration;
  private final WorkerSessionServerRuntime runtime = new WorkerSessionServerRuntime(log);

  public WorkerSessionServer(@NonNull WorkerSessionServerConfiguration configuration) {
    this.configuration = configuration;
  }

  @Override
  public synchronized void serve(WorkerSessionGrpcService service) throws IOException {
    startListener(
        NettyServerBuilder.forAddress(
                new InetSocketAddress(configuration.address(), configuration.port()))
            .addService(
                ServerInterceptors.intercept(service, new WorkerIdentityServerInterceptor())));
  }

  private void startListener(NettyServerBuilder builder) throws IOException {
    // A dead worker connection must be detected and closed so its upload admission slots are
    // released; without keepalive probes it would pin them until the OS gives up on the TCP peer.
    var keepalive = configuration.keepalive();
    runtime.start(
        Executors.newVirtualThreadPerTaskExecutor(),
        startingExecutor ->
            builder
                .executor(startingExecutor)
                .maxConcurrentCallsPerConnection(
                    WorkerSessionServerRuntime.MAXIMUM_CONCURRENT_CALLS_PER_CONNECTION)
                .maxInboundMessageSize(WorkerSessionServerRuntime.MAXIMUM_INBOUND_MESSAGE_BYTES)
                .keepAliveTime(keepalive.time().toMillis(), TimeUnit.MILLISECONDS)
                .keepAliveTimeout(keepalive.timeout().toMillis(), TimeUnit.MILLISECONDS)
                .permitKeepAliveTime(PERMITTED_CLIENT_KEEPALIVE_SECONDS, TimeUnit.SECONDS)
                .permitKeepAliveWithoutCalls(true)
                .build()
                .start());
  }

  public synchronized int port() {
    return runtime.server().getPort();
  }

  @Override
  public synchronized void close() {
    runtime.close();
  }
}
