package com.streamarr.server.domain.streaming;

import static com.streamarr.server.fixtures.StreamSessionFixture.abrSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.buildActiveSession;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.mintHandle;
import static com.streamarr.server.fixtures.WorkerVerifiedEncoderFixture.h264Nvenc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Stream Session Tests")
class StreamSessionTest {

  @Test
  @DisplayName("Should require a name when looking up a playlist rendition")
  void shouldRequireANameWhenLookingUpAPlaylistRendition() {
    var session = defaultSessionBuilder().build();
    assertThatNullPointerException()
        .isThrownBy(() -> session.audioRenditionNamed(null))
        .withMessageContaining("name");
  }

  @Test
  @DisplayName("Should reject a null playback authority when enforcing session invariants")
  void shouldRejectNullPlaybackAuthorityWhenEnforcingSessionInvariants() {
    var builder = StreamSession.builder();

    assertThatThrownBy(() -> builder.authority(null))
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("authority");
  }

  @Test
  @DisplayName("Should reject construction when the registration is missing")
  void shouldRejectConstructionWhenTheRegistrationIsMissing() {
    var builder =
        StreamSession.builder()
            .playbackSessionId(UUID.randomUUID())
            .authority(defaultPlaybackAuthorityBuilder().build())
            .mediaFileId(UUID.randomUUID());

    assertThatThrownBy(builder::build)
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("registration");
  }

  @Test
  @DisplayName("Should belong to a new registration when a stream session starts again")
  void shouldBelongToANewRegistrationWhenAStreamSessionStartsAgain() {
    var sessionId = UUID.randomUUID();
    var first = defaultSessionBuilder().sessionId(sessionId).build();

    var restarted = defaultSessionBuilder().sessionId(sessionId).build();

    assertThat(restarted.getSessionId()).isEqualTo(sessionId);
    assertThat(restarted.getRegistration()).isNotEqualTo(first.getRegistration());
  }

  @Test
  @DisplayName("Should keep the registration when a stream session is built for it")
  void shouldKeepTheRegistrationWhenAStreamSessionIsBuiltForIt() {
    var registration = StreamSessionRegistration.forStartOf(UUID.randomUUID());

    var session = defaultSessionBuilder().registration(registration).build();

    assertThat(session.getRegistration()).isEqualTo(registration);
    assertThat(session.getSessionId()).isEqualTo(registration.streamSessionId());
  }

  @Test
  @DisplayName("Should drop an earlier registration when the builder gets another identifier")
  void shouldDropAnEarlierRegistrationWhenTheBuilderGetsAnotherIdentifier() {
    var earlier = StreamSessionRegistration.forStartOf(UUID.randomUUID());
    var sessionId = UUID.randomUUID();

    var session = defaultSessionBuilder().registration(earlier).sessionId(sessionId).build();

    assertThat(session.getSessionId()).isEqualTo(sessionId);
    assertThat(session.getRegistration().id()).isNotEqualTo(earlier.id());
  }

  @Test
  @DisplayName("Should reject construction when the playback session id is missing")
  void shouldRejectConstructionWhenThePlaybackSessionIdIsMissing() {
    var builder =
        StreamSession.builder()
            .sessionId(UUID.randomUUID())
            .mediaFileId(UUID.randomUUID())
            .authority(defaultPlaybackAuthorityBuilder().build())
            .sourcePath(Path.of("/media/movie.mkv"));

    assertThatThrownBy(builder::build)
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("playbackSessionId");
  }

  @Test
  @DisplayName("Should reject construction when the media file id is missing")
  void shouldRejectConstructionWhenTheMediaFileIdIsMissing() {
    var builder =
        StreamSession.builder()
            .playbackSessionId(UUID.randomUUID())
            .authority(defaultPlaybackAuthorityBuilder().build())
            .sessionId(UUID.randomUUID());

    assertThatThrownBy(builder::build)
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("mediaFileId");
  }

  @Test
  @DisplayName("Should reject construction when the source path is missing")
  void shouldRejectConstructionWhenTheSourcePathIsMissing() {
    var builder =
        StreamSession.builder()
            .playbackSessionId(UUID.randomUUID())
            .sessionId(UUID.randomUUID())
            .mediaFileId(UUID.randomUUID())
            .authority(defaultPlaybackAuthorityBuilder().build());

    assertThatThrownBy(builder::build)
        .isInstanceOf(NullPointerException.class)
        .hasMessageContaining("sourcePath");
  }

  @Test
  @DisplayName(
      "Should reject direct mutation of the exposed variant handle map when enforcing session invariants")
  void shouldRejectDirectMutationOfExposedVariantHandleMapWhenEnforcingSessionInvariants() {
    var session = buildActiveSession();
    var handles = session.getVariantHandles();

    assertThatThrownBy(handles::clear).isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  @DisplayName(
      "Should reflect handle updates through the exposed variant handle map when enforcing session invariants")
  void shouldReflectHandleUpdatesThroughExposedVariantHandleMapWhenEnforcingSessionInvariants() {
    var session = buildActiveSession();

    session.setVariantHandle("720p", mintHandle(7L, TranscodeStatus.ACTIVE));

    assertThat(session.getVariantHandles()).containsKey("720p");
  }

  @Test
  @DisplayName("Should update the fallback when a variant restarts")
  void shouldUpdateTheFallbackWhenAVariantRestarts() {
    var session = abrSessionBuilder().build();
    var handles = session.getVariantHandles();
    var first = TranscodeHandle.remoteDispatch(UUID.randomUUID(), TranscodeStatus.ACTIVE, 7);
    session.installAcceptedAttempt("720p", first);
    assertThat(handles).containsEntry("720p", first);
    assertThat(session.getCurrentSegment()).isEqualTo(7);

    session.removeVariantHandle("720p");
    assertThat(handles).isEmpty();
    var restarted = TranscodeHandle.remoteDispatch(UUID.randomUUID(), TranscodeStatus.ACTIVE, 42);
    session.installAcceptedAttempt("720p", restarted);

    assertThat(handles).containsEntry("720p", restarted);
    assertThat(session.getCurrentSegment()).isEqualTo(42);
  }

  @Test
  @DisplayName(
      "Should leave the session unchanged when an accepted attempt lacks a label or handle")
  void shouldLeaveTheSessionUnchangedWhenAnAcceptedAttemptLacksALabelOrHandle() {
    var session = abrSessionBuilder().build();
    var handle = TranscodeHandle.remoteDispatch(UUID.randomUUID(), TranscodeStatus.ACTIVE, 7);

    assertThatNullPointerException()
        .isThrownBy(() -> session.installAcceptedAttempt(null, handle))
        .withMessageContaining("variantLabel");
    assertThatNullPointerException()
        .isThrownBy(() -> session.installAcceptedAttempt("720p", null))
        .withMessageContaining("handle");

    assertThat(session.getVariantHandles()).isEmpty();
    assertThat(session.getCurrentSegment()).isZero();
  }

  @ParameterizedTest
  @EnumSource(value = TranscodeStatus.class, mode = EnumSource.Mode.EXCLUDE, names = "ACTIVE")
  @DisplayName("Should suspend only active attempts when variant statuses differ")
  void shouldSuspendOnlyActiveAttemptsWhenVariantStatusesDiffer(TranscodeStatus status) {
    var session = abrSessionBuilder().build();
    var active = TranscodeHandle.remoteDispatch(UUID.randomUUID(), TranscodeStatus.ACTIVE, 12);
    var other = mintHandle(2L, status);
    session.installAcceptedAttempt("720p", active);
    session.setVariantHandle("1080p", other);
    var handles = session.getVariantHandles();

    session.suspendActiveVariants();

    assertThat(handles).containsEntry("720p", active.withStatus(TranscodeStatus.SUSPENDED));
    assertThat(handles.get("1080p")).isSameAs(other);
    assertThat(session.getCurrentSegment()).isEqualTo(12);
  }

  @Test
  @DisplayName("Should offer only the ladder's variants when the stream session has a ladder")
  void shouldOfferOnlyTheLaddersVariantsWhenTheStreamSessionHasALadder() {
    var session = abrSessionBuilder().build();

    assertThat(session.offersVariant("720p")).isTrue();
    assertThat(session.offersVariant("2160p")).isFalse();
    assertThat(session.offersVariant(StreamSession.defaultVariant())).isFalse();
  }

  @Test
  @DisplayName("Should offer only the default variant when the stream session has no ladder")
  void shouldOfferOnlyTheDefaultVariantWhenTheStreamSessionHasNoLadder() {
    var session = buildActiveSession();

    assertThat(session.offersVariant(StreamSession.defaultVariant())).isTrue();
    assertThat(session.offersVariant("720p")).isFalse();
  }

  @Test
  @DisplayName("Should start at segment 0 when no job attempt has started")
  void shouldStartAtSegment0WhenNoJobAttemptHasStarted() {
    assertThat(abrSessionBuilder().build().getCurrentSegment()).isZero();
  }

  @Test
  @DisplayName("Should return an empty handle when the variant is unknown")
  void shouldReturnAnEmptyHandleWhenTheVariantIsUnknown() {
    var session = defaultSessionBuilder().build();

    assertThat(session.getHandle()).isEmpty();
    assertThat(session.getVariantHandle("nope")).isEmpty();
  }

  @Test
  @DisplayName("Should hold no encoder for a variant when the stream session chose none for it")
  void shouldHoldNoEncoderForAVariantWhenTheStreamSessionChoseNoneForIt() {
    var session =
        abrSessionBuilder()
            .variantEncoders(Map.of("720p", new VariantEncoder(h264Nvenc(), EncoderPreset.FAST)))
            .build();

    assertThat(session.getVariantEncoder("1080p")).isEmpty();
    assertThat(defaultSessionBuilder().build().getVariantEncoder("720p")).isEmpty();
  }
}
