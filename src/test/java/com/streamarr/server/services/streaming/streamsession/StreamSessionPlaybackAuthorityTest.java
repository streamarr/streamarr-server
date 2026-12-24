package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommand;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultOptions;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultPlaybackAuthorityBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.identityFor;
import static com.streamarr.server.fixtures.StreamSessionFixture.playbackRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.exceptions.AuthenticationRequiredException;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.AuthenticatedIdentityFixture;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;

@Tag("UnitTest")
@DisplayName("Stream Session Playback Authority Tests")
class StreamSessionPlaybackAuthorityTest {

  private final StreamSessionServiceRig rig = StreamSessionServiceRig.builder().build();
  private final StreamSessionService service = rig.service();
  private final FakePlaybackAuthorityGate authorityGate = rig.authorityGate();
  private final FakeTranscodeExecutor transcodeExecutor = rig.transcodeExecutor();

  @Test
  @DisplayName("Should propagate authority failure when accessing a session")
  void shouldPropagateAuthorityFailureWhenAccessingSession() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    authorityGate.failWith(
        new DataAccessResourceFailureException("authority database unavailable"));

    assertThatThrownBy(() -> accessSession(session)).isInstanceOf(DataAccessException.class);
  }

  @Test
  @DisplayName("Should propagate authority failure and start no transcode when creating a session")
  void shouldPropagateAuthorityFailureWhenCreatingSession() {
    var file = seedMediaFile();
    var fileId = file.getId();
    var profileId = UUID.randomUUID();
    var options = defaultOptions();
    authorityGate.failWith(
        new DataAccessResourceFailureException("authority database unavailable"));

    assertThatThrownBy(() -> createSession(fileId, profileId, options))
        .isInstanceOf(DataAccessException.class);
    assertThat(transcodeExecutor.getStarted()).isEmpty();
  }

  @Test
  @DisplayName("Should answer that the stream session is missing when none has the identifier")
  void shouldAnswerThatTheStreamSessionIsMissingWhenNoneHasTheIdentifier() {
    authorityGate.failWith(new IllegalStateException("Authority must not be checked"));

    var access = service.accessSession(playbackRequest(defaultSessionBuilder().build()));

    assertThat(access).isEqualTo(new StreamSessionAccess.Missing());
  }

  @Test
  @DisplayName("Should refuse a request without counting it when another Profile sends it")
  void shouldRefuseARequestWithoutCountingItWhenAnotherProfileSendsIt() {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    var lastAccessedAt = session.getLastAccessedAt();
    var otherAuthority = defaultPlaybackAuthorityBuilder().build();
    var request =
        PlaybackRequest.builder()
            .streamSessionId(session.getStreamSessionId())
            .identity(identityFor(otherAuthority))
            .delivery(StreamDelivery.HLS)
            .build();

    var access = service.accessSession(request);

    assertThat(access).isEqualTo(new StreamSessionAccess.Refused());
    assertThat(session.getLastAccessedAt()).isEqualTo(lastAccessedAt);
  }

  @Test
  @DisplayName("Should refuse a request when live playback authority is denied")
  void shouldRefuseARequestWhenLivePlaybackAuthorityIsDenied() {
    var session = createSession(seedMediaFile().getId(), UUID.randomUUID(), defaultOptions());
    authorityGate.deny();

    var access = service.accessSession(playbackRequest(session));

    assertThat(access).isEqualTo(new StreamSessionAccess.Refused());
  }

  @Test
  @DisplayName("Should refuse session creation when live playback authority is denied")
  void shouldRefuseSessionCreationWhenLivePlaybackAuthorityIsDenied() {
    var file = seedMediaFile();
    var command = createStreamSessionCommand(file.getId(), UUID.randomUUID(), defaultOptions());
    authorityGate.deny();

    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(AuthenticationRequiredException.class);
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStarted()).isEmpty();
  }

  @Test
  @DisplayName("Should require authentication when session creation carries no selected Profile")
  void shouldRequireAuthenticationWhenSessionCreationCarriesNoSelectedProfile() {
    var file = seedMediaFile();
    var command =
        createStreamSessionCommandBuilder(file.getId(), UUID.randomUUID())
            .identity(AuthenticatedIdentityFixture.accountScopedBuilder().build())
            .build();

    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(AuthenticationRequiredException.class);
    assertThat(service.getActiveSessionCount()).isZero();
  }

  @Test
  @DisplayName(
      "Should refuse session creation as unavailable when no playback authority decision is made")
  void shouldRefuseSessionCreationAsUnavailableWhenNoPlaybackAuthorityDecisionIsMade() {
    var file = seedMediaFile();
    var command = createStreamSessionCommand(file.getId(), UUID.randomUUID(), defaultOptions());
    authorityGate.cannotDecide();

    assertThatThrownBy(() -> service.createSession(command))
        .isInstanceOf(AuthorizationUnavailableException.class);
    assertThat(service.getActiveSessionCount()).isZero();
    assertThat(transcodeExecutor.getStarted()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should refuse session access as unavailable when no playback authority decision is made")
  void shouldRefuseSessionAccessAsUnavailableWhenNoPlaybackAuthorityDecisionIsMade() {
    var file = seedMediaFile();
    var session = createSession(file.getId(), UUID.randomUUID(), defaultOptions());
    authorityGate.cannotDecide();

    assertThatThrownBy(() -> accessSession(session))
        .isInstanceOf(AuthorizationUnavailableException.class);
  }

  private MediaFile seedMediaFile() {
    return rig.seedMediaFile();
  }

  private StreamSession createSession(UUID mediaFileId, UUID profileId, StreamingOptions options) {
    return rig.createSession(mediaFileId, profileId, options);
  }

  private Optional<StreamSession> accessSession(StreamSession session) {
    return rig.accessSession(session);
  }
}
