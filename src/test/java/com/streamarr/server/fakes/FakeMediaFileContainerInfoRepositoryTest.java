package com.streamarr.server.fakes;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.ChapterKnowledge;
import com.streamarr.server.domain.streaming.KeyframeKnowledge;
import com.streamarr.server.domain.streaming.KeyframePacketScanReason;
import com.streamarr.server.domain.streaming.KeyframePosition;
import com.streamarr.server.domain.streaming.KeyframePositionSource;
import com.streamarr.server.domain.streaming.KeyframePositions;
import com.streamarr.server.domain.streaming.ProbeContainer;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.fixtures.PersistedProbeFixture;
import com.streamarr.server.repositories.KeptKeyframePositionsRepositoryContract;
import com.streamarr.server.repositories.MediaFileContainerInfoRepositoryContract;
import com.streamarr.server.repositories.ProbePlaybackFactsRepositoryContract;
import com.streamarr.server.repositories.StreamMeasurementRepositoryContract;
import com.streamarr.server.repositories.media.MediaFileContainerInfoRepository;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Fake Media File Container Info Repository Tests")
class FakeMediaFileContainerInfoRepositoryTest
    implements KeptKeyframePositionsRepositoryContract,
        MediaFileContainerInfoRepositoryContract,
        ProbePlaybackFactsRepositoryContract,
        StreamMeasurementRepositoryContract {

  private final FakeMediaFileContainerInfoRepository repository =
      new FakeMediaFileContainerInfoRepository();

  @Test
  @DisplayName("Should read an outcome back when a test stores one with kept keyframe positions")
  void shouldReadAnOutcomeBackWhenATestStoresOneWithKeptKeyframePositions() {
    var mediaFileId = createMediaFile();
    var positions =
        KeyframePositions.builder()
            .streamIndex(0)
            .timeBaseNumerator(1)
            .timeBaseDenominator(90_000)
            .source(KeyframePositionSource.PACKET_SCAN)
            .keyframes(List.of(new KeyframePosition(0, 0)))
            .build();
    var outcome =
        PersistedProbeFixture.storedOutcomeBuilder()
            .outcome(
                new ProbeOutcome.Success(
                    ProbeContainer.builder().chapters(new ChapterKnowledge.Omitted()).build(),
                    List.of(StreamInfo.builder().index(0).codecType("video").build()),
                    new KeyframeKnowledge.PacketScanRequiredWithKeptPositions(
                        KeyframePacketScanReason.NO_CONTAINER_INDEX, positions)))
            .build();

    repository.store(mediaFileId, outcome);

    assertThat(repository.findByMediaFileId(mediaFileId)).contains(outcome);
  }

  @Override
  public MediaFileContainerInfoRepository repository() {
    return repository;
  }

  // The fake treats every media file id as existing until it is deleted, so a new id is enough.
  @Override
  public UUID createMediaFile() {
    return UUID.randomUUID();
  }

  @Override
  public void deleteMediaFile(UUID mediaFileId) {
    repository.deleteMediaFile(mediaFileId);
  }

  @Override
  public <T> T inTransaction(Supplier<T> work) {
    return work.get();
  }
}
