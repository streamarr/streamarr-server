package com.streamarr.server.services.streaming.remote.protocol;

import com.streamarr.server.domain.streaming.PreemptionPolicy;
import lombok.NonNull;

public final class RemotePreemptionPolicyMapper {

  private RemotePreemptionPolicyMapper() {}

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  public static com.streamarr.transcode.v1.PreemptionPolicy toProto(
      @NonNull PreemptionPolicy policy) {
    return switch (policy) {
      case NEVER -> com.streamarr.transcode.v1.PreemptionPolicy.PREEMPTION_POLICY_NEVER;
      case LEFT_VARIANT ->
          com.streamarr.transcode.v1.PreemptionPolicy.PREEMPTION_POLICY_LEFT_VARIANT;
    };
  }
}
