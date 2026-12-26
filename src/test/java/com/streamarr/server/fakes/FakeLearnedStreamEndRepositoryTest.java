package com.streamarr.server.fakes;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.LearnedStreamEnd;
import com.streamarr.server.domain.media.PersistedProbeOutcome;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePacketScanReason;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.SourceStreamEnd;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.task.KeyframePacketScanPublication;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fixtures.PersistedProbeFixture;
import com.streamarr.server.repositories.LearnedStreamEndRepositoryContract;
import com.streamarr.server.repositories.media.LearnedStreamEndRepository;
import com.streamarr.server.support.BoundedTask;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Fake Learned Stream End Repository Tests")
class FakeLearnedStreamEndRepositoryTest implements LearnedStreamEndRepositoryContract {

  private static final Duration BOUND = Duration.ofSeconds(5);

  private final AtomicReference<Runnable> beforeNextOutcomeRead = new AtomicReference<>(() -> {});
  private final FakeMediaFileContainerInfoRepository probeOutcomes =
      new FakeMediaFileContainerInfoRepository() {
        @Override
        public Optional<PersistedProbeOutcome> findByMediaFileId(UUID mediaFileId) {
          beforeNextOutcomeRead.getAndSet(() -> {}).run();
          return super.findByMediaFileId(mediaFileId);
        }
      };
  private final FakeLearnedStreamEndRepository repository =
      new FakeLearnedStreamEndRepository(probeOutcomes);

  @Test
  @DisplayName("Should store an end when a packet scan is published while the outcome is read")
  void shouldStoreAnEndWhenAPacketScanIsPublishedWhileTheOutcomeIsRead() {
    var mediaFileId = createMediaFile();
    var snapshot = new SourceFileSnapshot(1234, Instant.EPOCH);
    storeProbeOutcomeNeedingPacketScan(mediaFileId, snapshot);
    var scannedEnds = List.of(new SourceStreamEnd(0, Duration.ofSeconds(90)));
    beforeNextOutcomeRead.set(() -> {
      try (var scan =
          BoundedTask.start(() -> publishKeyframePacketScan(mediaFileId, snapshot, scannedEnds))) {
        assertThat(scan.await(BOUND)).isTrue();
      } catch (Exception failure) {
        throw new AssertionError("The packet scan waited for the end's repository", failure);
      }
    });
    var end =
        LearnedStreamEnd.builder()
            .mediaFileId(mediaFileId)
            .snapshot(snapshot)
            .streamIndex(1)
            .endTime(Duration.ofSeconds(84))
            .build();

    assertThat(repository.store(end)).isTrue();
  }

  @Override
  public LearnedStreamEndRepository repository() {
    return repository;
  }

  @Override
  public UUID createMediaFile() {
    return UUID.randomUUID();
  }

  @Override
  public void storeProbeOutcome(UUID mediaFileId, SourceFileSnapshot snapshot) {
    probeOutcomes.store(
        mediaFileId, PersistedProbeFixture.storedOutcomeBuilder().snapshot(snapshot).build());
  }

  @Override
  public void storeProbeOutcomeNeedingPacketScan(UUID mediaFileId, SourceFileSnapshot snapshot) {
    probeOutcomes.publish(
        ProbePublication.builder()
            .mediaFileId(mediaFileId)
            .snapshot(snapshot)
            .probeVersion(ProbeVersion.CURRENT)
            .outcome(
                new ProbeOutcome.Success(
                    ProbeContainer.builder().build(),
                    List.of(StreamInfo.builder().index(0).codecType("video").build()),
                    new KeyframeKnowledge.PacketScanRequired(
                        KeyframePacketScanReason.NO_CONTAINER_INDEX)))
            .build());
  }

  @Override
  public boolean publishKeyframePacketScan(
      UUID mediaFileId, SourceFileSnapshot snapshot, List<SourceStreamEnd> streamEnds) {
    return probeOutcomes.publishKeyframePacketScan(
        KeyframePacketScanPublication.builder()
            .mediaFileId(mediaFileId)
            .snapshot(snapshot)
            .probeVersion(ProbeVersion.CURRENT)
            .keyframes(
                new KeyframeKnowledge.Known(
                    KeyframePositions.builder()
                        .streamIndex(0)
                        .timeBaseNumerator(1)
                        .timeBaseDenominator(90_000)
                        .source(KeyframePositionSource.PACKET_SCAN)
                        .keyframes(List.of(new KeyframePosition(0, 0)))
                        .build()))
            .streamEnds(streamEnds)
            .build());
  }
}
