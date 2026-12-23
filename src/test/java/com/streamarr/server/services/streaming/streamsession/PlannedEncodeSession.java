package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.av1EntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.defaultDeclarationBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.VideoPlaybackFactsFixture.dolbyVisionProfile5;
import static com.streamarr.server.fixtures.VideoPlaybackFactsFixture.rangeWithoutEnhancement;
import static com.streamarr.server.fixtures.VideoPlaybackFactsFixture.sdrH264FactsBuilder;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.fileWith;
import static com.streamarr.server.services.streaming.streamsession.ImageSubtitleSessions.subtitleTrack;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.ExecutionTargetId;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.ProbedCodecFamily;
import com.streamarr.server.domain.streaming.SubtitleLayerFormat;
import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.server.domain.streaming.WorkerVerifiedEncoder;
import com.streamarr.server.services.mutation.Outcome;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/** The first request from HLS session creation, before a worker takes the job. */
public record PlannedEncodeSession(CompatibleBase sourceBase, int sourceBitDepth) {

  public Outcome<TranscodeRequest, CreateStreamSessionRejection> plan(
      List<WorkerVerifiedEncoder> encoders, List<SubtitleLayerFormat> layer) {
    var rig = new AudioSessionRig();
    var workers = rig.transcodeExecutor();
    workers.setEncodableVideoCodecFamilies(Set.of("av1"));
    var targets = new ArrayList<ExecutionTargetId>();
    for (var encoder : encoders) {
      var target = new ExecutionTargetId("worker-" + targets.size());
      workers.setTargetEncoders(target, List.of(encoder));
      targets.add(target);
    }

    workers.setExecutionTargets(targets);

    var av1 =
        av1EntryBuilder()
            .compatibleBases(List.of(CompatibleBase.SDR, CompatibleBase.PQ, CompatibleBase.HLG))
            .build();
    var client =
        defaultDeclarationBuilder().video(List.of(av1)).subtitleLayerFormats(layer).build();
    var request =
        fileWith(subtitleTrack("hdmv_pgs_subtitle"))
            .probe(source())
            .declaration(client)
            .subtitleTrackChoice(new SubtitleTrackChoice.AtPosition(0));

    return rig.requestSession(request)
        .map(session -> {
          var started = workers.getStartedRequests();
          assertThat(started).hasSize(1);
          var decision = started.getFirst().transcodeDecision();
          assertThat(decision.plannedVideoOutput())
              .isEqualTo(session.getTranscodeDecision().plannedVideoOutput());
          assertThat(decision.burnedInSubtitle())
              .isEqualTo(session.getTranscodeDecision().burnedInSubtitle());
          return started.getFirst();
        });
  }

  private MediaProbe.MediaProbeBuilder source() {
    var range =
        sourceBase == CompatibleBase.NONE
            ? dolbyVisionProfile5()
            : rangeWithoutEnhancement(sourceBase);
    var facts =
        sdrH264FactsBuilder()
            .streamIndex(0)
            .dynamicRange(range)
            .bitDepth(OptionalInt.of(sourceBitDepth));
    if (sourceBitDepth == 8) {
      return defaultProbeBuilder()
          .videoCodec("h264")
          .videoPlaybackFacts(Optional.of(facts.build()));
    }

    var hevc =
        facts
            .codecFamily(Optional.of(ProbedCodecFamily.HEVC))
            .codecString(Optional.of("hvc1.2.4.L150.90"))
            .build();
    return defaultProbeBuilder().videoCodec("hevc").videoPlaybackFacts(Optional.of(hevc));
  }
}
