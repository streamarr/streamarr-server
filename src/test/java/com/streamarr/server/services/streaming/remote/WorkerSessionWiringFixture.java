package com.streamarr.server.services.streaming.remote;

public final class WorkerSessionWiringFixture {
  private WorkerSessionWiringFixture() {}

  public record PlacementReach(WorkerPlacement placement) {}

  public record RoutesReach(WorkerSessionGrpcService.Routes routes) {}

  public record AttemptsReach(JobAttempts attempts) {}
}
