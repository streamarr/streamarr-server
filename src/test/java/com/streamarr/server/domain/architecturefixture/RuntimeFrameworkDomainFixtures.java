package com.streamarr.server.domain.architecturefixture;

import com.github.kagkarlsson.scheduler.Scheduler;
import com.google.protobuf.ByteString;
import io.grpc.ManagedChannel;
import org.springframework.context.ApplicationContext;

public final class RuntimeFrameworkDomainFixtures {

  private RuntimeFrameworkDomainFixtures() {}

  public record GrpcDependency(ManagedChannel channel) {}

  public record ProtobufDependency(ByteString bytes) {}

  public record SpringDependency(ApplicationContext context) {}

  public record SchedulingDependency(Scheduler scheduler) {}
}
