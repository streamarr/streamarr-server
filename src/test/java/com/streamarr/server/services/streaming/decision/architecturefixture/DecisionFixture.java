package com.streamarr.server.services.streaming.decision.architecturefixture;

import com.streamarr.server.services.streaming.ConnectedWorkers;
import com.streamarr.server.services.streaming.JobAttemptControl;
import com.streamarr.server.services.streaming.events.StreamingEventFixture.RemoteDependency;
import com.streamarr.server.services.streaming.playlist.architecturefixture.PlaylistFixture;

public record DecisionFixture(PlaylistFixture playlist) {

  public record ThroughEvent(RemoteDependency event) {}

  public record ReceivesConnectedWorkers(ConnectedWorkers connectedWorkers) {}

  public record ReceivesJobAttemptControl(JobAttemptControl jobAttemptControl) {}

  public interface WiderInterface extends ConnectedWorkers, JobAttemptControl {}

  public record ReceivesAWiderInterface(WiderInterface workers) {}
}
