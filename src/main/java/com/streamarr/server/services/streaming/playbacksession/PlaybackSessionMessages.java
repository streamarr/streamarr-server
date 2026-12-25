package com.streamarr.server.services.streaming.playbacksession;

import static com.streamarr.server.services.streaming.ProtobufEnums.fromProtobuf;
import static com.streamarr.server.services.streaming.ProtobufEnums.requiredFromProtobuf;
import static com.streamarr.server.services.streaming.ProtobufEnums.toProtobuf;

import com.streamarr.identity.v1.Passport;
import com.streamarr.playback.v1.PlaybackDecisionProto;
import com.streamarr.playback.v1.PlaybackSessionProto;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.ImageSubtitleTrack;
import com.streamarr.server.domain.streaming.PgsDocument;
import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ReplacementAudioTrack;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.services.streaming.CreateStreamSessionRejection;
import com.streamarr.server.services.streaming.PlaybackDecisionMessages;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import lombok.NonNull;

/**
 * Writes a playback session's change into its protobuf message and reads it back. Reading refuses a
 * message that leaves out a required part or names a value that this server instance does not know.
 */
public final class PlaybackSessionMessages {

  private PlaybackSessionMessages() {}

  public static PlaybackSessionProto.PlaybackSessionChanged toMessage(
      @NonNull UUID serverInstanceId, @NonNull PlaybackSessionChange change) {
    var owner = change.owner();
    return PlaybackSessionProto.PlaybackSessionChanged.newBuilder()
        .setServerInstanceId(serverInstanceId.toString())
        .setPassport(
            Passport.newBuilder()
                .setAccountId(owner.accountId().toString())
                .setProfileId(owner.profileId().toString()))
        .setAuthSessionId(owner.authSessionId().toString())
        .setHouseholdId(owner.householdId().toString())
        .setPlaybackSession(playbackSession(change.details()))
        .addAllReplacementSubtitleTracks(
            each(change.replacementSubtitleTracks(), PlaybackSessionMessages::replacementTrack))
        .build();
  }

  public static PlaybackSessionChange fromMessage(
      @NonNull PlaybackSessionProto.PlaybackSessionChanged message) {
    var passport = message.getPassport();
    return PlaybackSessionChange.builder()
        .owner(
            PlaybackAuthority.builder()
                .authSessionId(UUID.fromString(message.getAuthSessionId()))
                .accountId(UUID.fromString(passport.getAccountId()))
                .householdId(UUID.fromString(message.getHouseholdId()))
                .profileId(UUID.fromString(passport.getProfileId()))
                .build())
        .details(playbackSession(message.getPlaybackSession()))
        .replacementSubtitleTracks(
            each(message.getReplacementSubtitleTracksList(), PlaybackSessionMessages::replacement))
        .build();
  }

  private static PlaybackSessionProto.PlaybackSession playbackSession(
      PlaybackSessionDetails details) {
    var message =
        PlaybackSessionProto.PlaybackSession.newBuilder()
            .setId(details.id().toString())
            .setFormatAttemptCount(details.formatAttemptCount())
            .setMaximumFormatAttempts(details.maximumFormatAttempts())
            .setRequestedChoice(quality(details.requestedChoice()))
            .setPlaybackChoice(quality(details.playbackChoice()))
            .addAllOfferedChoices(each(details.offeredChoices(), PlaybackSessionMessages::quality))
            .addAllImageSubtitleTracks(
                each(details.imageSubtitleTracks(), PlaybackSessionMessages::imageTrack))
            .addAllDecisions(each(details.decisions(), PlaybackDecisionMessages::toMessage));
    details
        .formatChange()
        .ifPresent(change ->
            message.setFormatChange(
                toProtobuf(change, PlaybackSessionProto.PlaybackFormatChange.class)));
    details
        .formatChangeCause()
        .ifPresent(budget ->
            message.setFormatChangeCause(
                PlaybackSessionProto.UploadBudgetCause.newBuilder()
                    .setInternetUploadMegabitsPerSecond(budget.internetUploadMegabitsPerSecond())));
    details
        .trackSwitchFailure()
        .ifPresent(track ->
            message.setTrackSwitchFailure(
                toProtobuf(track, PlaybackSessionProto.SwitchedTrack.class)));
    var withAttempt =
        switch (details.currentFormatAttempt()) {
          case PlaybackSessionDetails.FormatAttempt.Pending(var streamSessionId) ->
              message.setPending(
                  PlaybackSessionProto.PendingFormatAttempt.newBuilder()
                      .setStreamSessionId(streamSessionId.toString()));
          case PlaybackSessionDetails.FormatAttempt.Ready(var streamSession) ->
              message.setReady(streamSession(streamSession));
          case PlaybackSessionDetails.FormatAttempt.Failed(var streamSessionId, var reason) ->
              message.setFailed(failed(reason).setStreamSessionId(streamSessionId.toString()));
        };
    return withAttempt.build();
  }

  private static PlaybackSessionDetails playbackSession(
      PlaybackSessionProto.PlaybackSession message) {
    return PlaybackSessionDetails.builder()
        .id(UUID.fromString(message.getId()))
        .formatAttemptCount(message.getFormatAttemptCount())
        .maximumFormatAttempts(message.getMaximumFormatAttempts())
        .requestedChoice(quality(message.getRequestedChoice()))
        .playbackChoice(quality(message.getPlaybackChoice()))
        .formatChange(fromProtobuf(message.getFormatChange(), PlaybackFormatChange.class))
        .formatChangeCause(formatChangeCause(message))
        .offeredChoices(each(message.getOfferedChoicesList(), PlaybackSessionMessages::quality))
        .imageSubtitleTracks(
            each(message.getImageSubtitleTracksList(), PlaybackSessionMessages::imageTrack))
        .currentFormatAttempt(formatAttempt(message))
        .decisions(each(message.getDecisionsList(), PlaybackDecisionMessages::fromMessage))
        .trackSwitchFailure(fromProtobuf(message.getTrackSwitchFailure(), SwitchedTrack.class))
        .build();
  }

  private static Optional<UploadBudgetCause> formatChangeCause(
      PlaybackSessionProto.PlaybackSession message) {
    if (!message.hasFormatChangeCause()) {
      return Optional.empty();
    }

    return Optional.of(
        new UploadBudgetCause(message.getFormatChangeCause().getInternetUploadMegabitsPerSecond()));
  }

  private static PlaybackSessionDetails.FormatAttempt formatAttempt(
      PlaybackSessionProto.PlaybackSession message) {
    return switch (message.getCurrentFormatAttemptCase()) {
      case PENDING ->
          new PlaybackSessionDetails.FormatAttempt.Pending(
              UUID.fromString(message.getPending().getStreamSessionId()));
      case READY ->
          new PlaybackSessionDetails.FormatAttempt.Ready(streamSession(message.getReady()));
      case FAILED ->
          new PlaybackSessionDetails.FormatAttempt.Failed(
              UUID.fromString(message.getFailed().getStreamSessionId()),
              failure(message.getFailed()));
      case CURRENTFORMATATTEMPT_NOT_SET -> throw unknown("format attempt");
    };
  }

  private static PlaybackSessionProto.FailedFormatAttempt.Builder failed(
      PlaybackSessionFailure reason) {
    var message = PlaybackSessionProto.FailedFormatAttempt.newBuilder();
    return switch (reason) {
      case PlaybackSessionFailure.OutputMismatch() ->
          message.setOutputMismatch(PlaybackSessionProto.OutputMismatch.getDefaultInstance());
      case PlaybackSessionFailure.InvalidSpecification() ->
          message.setInvalidSpecification(
              PlaybackSessionProto.InvalidSpecification.getDefaultInstance());
      case PlaybackSessionFailure.DolbyVisionConversionFailed() ->
          message.setDolbyVisionConversionFailed(
              PlaybackSessionProto.DolbyVisionConversionFailed.getDefaultInstance());
      case PlaybackSessionFailure.FirstSegmentOpenedLate() ->
          message.setFirstSegmentOpenedLate(
              PlaybackSessionProto.FirstSegmentOpenedLate.getDefaultInstance());
      case PlaybackSessionFailure.FixedFormatFailed(var failure) ->
          message.setFixedFormatFailed(
              toProtobuf(failure, PlaybackSessionProto.PlaybackFormatFailure.class));
      case PlaybackSessionFailure.AttemptsExhausted() ->
          message.setAttemptsExhausted(PlaybackSessionProto.AttemptsExhausted.getDefaultInstance());
      case PlaybackSessionFailure.CreationRejected(var rejection) ->
          message.setCreationRejected(rejection(rejection));
      case PlaybackSessionFailure.StartupFailed() ->
          message.setStartupFailed(PlaybackSessionProto.StartupFailed.getDefaultInstance());
    };
  }

  private static PlaybackSessionFailure failure(PlaybackSessionProto.FailedFormatAttempt message) {
    return switch (message.getReasonCase()) {
      case OUTPUT_MISMATCH -> new PlaybackSessionFailure.OutputMismatch();
      case INVALID_SPECIFICATION -> new PlaybackSessionFailure.InvalidSpecification();
      case DOLBY_VISION_CONVERSION_FAILED ->
          new PlaybackSessionFailure.DolbyVisionConversionFailed();
      case FIRST_SEGMENT_OPENED_LATE -> new PlaybackSessionFailure.FirstSegmentOpenedLate();
      case FIXED_FORMAT_FAILED ->
          new PlaybackSessionFailure.FixedFormatFailed(
              requiredFromProtobuf(message.getFixedFormatFailed(), PlaybackFormatFailure.class));
      case ATTEMPTS_EXHAUSTED -> new PlaybackSessionFailure.AttemptsExhausted();
      case CREATION_REJECTED ->
          new PlaybackSessionFailure.CreationRejected(rejection(message.getCreationRejected()));
      case STARTUP_FAILED -> new PlaybackSessionFailure.StartupFailed();
      case REASON_NOT_SET -> throw unknown("failure");
    };
  }

  private static PlaybackSessionProto.CreateStreamSessionRejection rejection(
      CreateStreamSessionRejection rejection) {
    var message = PlaybackSessionProto.CreateStreamSessionRejection.newBuilder();
    var withRejection =
        switch (rejection) {
          case CreateStreamSessionRejection.TranscodeCapacityUnavailable() ->
              message.setTranscodeCapacityUnavailable(
                  PlaybackSessionProto.TranscodeCapacityUnavailable.getDefaultInstance());
          case CreateStreamSessionRejection.MediaFileNotFound(var mediaFileId) ->
              message.setMediaFileNotFound(
                  PlaybackSessionProto.MediaFileNotFound.newBuilder()
                      .setMediaFileId(mediaFileId.toString()));
          case CreateStreamSessionRejection.NoEligibleVideoFormat() ->
              message.setNoEligibleVideoFormat(
                  PlaybackSessionProto.NoEligibleVideoFormat.getDefaultInstance());
          case CreateStreamSessionRejection.ProbeNotReady() ->
              message.setProbeNotReady(PlaybackSessionProto.ProbeNotReady.getDefaultInstance());
          case CreateStreamSessionRejection.ProbeFailed(var error) ->
              message.setProbeFailed(toProtobuf(error, PlaybackSessionProto.ProbeError.class));
          case CreateStreamSessionRejection.FrameRateUnknown() ->
              message.setFrameRateUnknown(
                  PlaybackSessionProto.FrameRateUnknown.getDefaultInstance());
          case CreateStreamSessionRejection.InvalidPictureSize() ->
              message.setInvalidPictureSize(
                  PlaybackSessionProto.InvalidPictureSize.getDefaultInstance());
          case CreateStreamSessionRejection.NoMediaSegments() ->
              message.setNoMediaSegments(PlaybackSessionProto.NoMediaSegments.getDefaultInstance());
          case CreateStreamSessionRejection.StartPositionOutOfRange() ->
              message.setStartPositionOutOfRange(
                  PlaybackSessionProto.StartPositionOutOfRange.getDefaultInstance());
          case CreateStreamSessionRejection.StreamUrlTooLong() ->
              message.setStreamUrlTooLong(
                  PlaybackSessionProto.StreamUrlTooLong.getDefaultInstance());
        };
    return withRejection.build();
  }

  private static CreateStreamSessionRejection rejection(
      PlaybackSessionProto.CreateStreamSessionRejection message) {
    return switch (message.getRejectionCase()) {
      case TRANSCODE_CAPACITY_UNAVAILABLE ->
          new CreateStreamSessionRejection.TranscodeCapacityUnavailable();
      case MEDIA_FILE_NOT_FOUND ->
          new CreateStreamSessionRejection.MediaFileNotFound(
              UUID.fromString(message.getMediaFileNotFound().getMediaFileId()));
      case NO_ELIGIBLE_VIDEO_FORMAT -> new CreateStreamSessionRejection.NoEligibleVideoFormat();
      case PROBE_NOT_READY -> new CreateStreamSessionRejection.ProbeNotReady();
      case PROBE_FAILED ->
          new CreateStreamSessionRejection.ProbeFailed(
              requiredFromProtobuf(message.getProbeFailed(), ProbeError.class));
      case FRAME_RATE_UNKNOWN -> new CreateStreamSessionRejection.FrameRateUnknown();
      case INVALID_PICTURE_SIZE -> new CreateStreamSessionRejection.InvalidPictureSize();
      case NO_MEDIA_SEGMENTS -> new CreateStreamSessionRejection.NoMediaSegments();
      case START_POSITION_OUT_OF_RANGE ->
          new CreateStreamSessionRejection.StartPositionOutOfRange();
      case STREAM_URL_TOO_LONG -> new CreateStreamSessionRejection.StreamUrlTooLong();
      case REJECTION_NOT_SET -> throw unknown("rejection");
    };
  }

  private static PlaybackSessionProto.StreamSession streamSession(StreamSessionDetails session) {
    var message =
        PlaybackSessionProto.StreamSession.newBuilder()
            .setId(session.id().toString())
            .setOwnerProfileId(session.ownerProfileId().toString())
            .setMediaEnd(duration(session.mediaEnd()))
            .setSignedDecisions(session.signedDecisions())
            .setVideoRange(toProtobuf(session.videoRange(), PlaybackDecisionProto.VideoRange.class))
            .setUploadBudgetUse(
                toProtobuf(session.uploadBudgetUse(), PlaybackSessionProto.UploadBudgetUse.class))
            .addAllSubtitleTracks(each(session.subtitleTracks(), PlaybackSessionMessages::subtitle))
            .addAllPgsDocuments(each(session.pgsDocuments(), PlaybackSessionMessages::pgsDocument))
            .addAllFonts(each(session.fonts(), PlaybackSessionMessages::font));
    session.startPosition().ifPresent(position -> message.setStartPosition(duration(position)));
    session
        .audioSelection()
        .ifPresent(selection -> message.setAudioSelection(audioSelection(selection)));
    var withDelivery =
        switch (session.delivery()) {
          case StreamSessionDetails.Hls hls -> message.setHls(hls(hls));
          case StreamSessionDetails.DirectPlay directPlay ->
              message.setDirectPlay(directPlay(directPlay));
        };
    return withDelivery.build();
  }

  private static StreamSessionDetails streamSession(PlaybackSessionProto.StreamSession message) {
    return StreamSessionDetails.builder()
        .id(UUID.fromString(message.getId()))
        .ownerProfileId(UUID.fromString(message.getOwnerProfileId()))
        .mediaEnd(duration(required(message.hasMediaEnd(), message::getMediaEnd, "media end")))
        .signedDecisions(nonBlank(message.getSignedDecisions(), "signed decisions"))
        .videoRange(requiredFromProtobuf(message.getVideoRange(), VideoRange.class))
        // A server instance without an upload budget leaves it out (ADR 0120).
        .uploadBudgetUse(
            fromProtobuf(message.getUploadBudgetUse(), UploadBudgetUse.class)
                .orElse(UploadBudgetUse.BUDGET_OFF))
        .startPosition(
            optional(message.hasStartPosition(), () -> duration(message.getStartPosition())))
        .subtitleTracks(each(message.getSubtitleTracksList(), PlaybackSessionMessages::subtitle))
        .pgsDocuments(each(message.getPgsDocumentsList(), PlaybackSessionMessages::pgsDocument))
        .fonts(each(message.getFontsList(), PlaybackSessionMessages::font))
        .audioSelection(
            optional(
                message.hasAudioSelection(), () -> audioSelection(message.getAudioSelection())))
        .delivery(delivery(message))
        .build();
  }

  private static StreamSessionDetails.Delivery delivery(
      PlaybackSessionProto.StreamSession message) {
    return switch (message.getDeliveryCase()) {
      case HLS -> hls(message.getHls());
      case DIRECT_PLAY -> directPlay(message.getDirectPlay());
      case DELIVERY_NOT_SET -> throw unknown("delivery");
    };
  }

  private static PlaybackSessionProto.HlsDelivery hls(StreamSessionDetails.Hls hls) {
    var message =
        PlaybackSessionProto.HlsDelivery.newBuilder()
            .setTranscodeMode(
                toProtobuf(hls.transcodeMode(), PlaybackSessionProto.TranscodeMode.class))
            .addAllReplacementAudioTracks(
                each(hls.replacementAudioTracks(), PlaybackSessionMessages::replacementAudio));
    hls.normalEnd().ifPresent(end -> message.setNormalEnd(duration(end)));
    hls.startingSubtitleRendition()
        .ifPresent(track -> message.setStartingSubtitleRendition(subtitle(track)));
    hls.burnedInSubtitleTrackPosition().ifPresent(message::setBurnedInSubtitleTrackPosition);
    return message.build();
  }

  private static StreamSessionDetails.Hls hls(PlaybackSessionProto.HlsDelivery message) {
    return StreamSessionDetails.Hls.builder()
        .transcodeMode(requiredFromProtobuf(message.getTranscodeMode(), TranscodeMode.class))
        .replacementAudioTracks(
            each(
                message.getReplacementAudioTracksList(), PlaybackSessionMessages::replacementAudio))
        .normalEnd(optional(message.hasNormalEnd(), () -> duration(message.getNormalEnd())))
        .startingSubtitleRendition(
            optional(
                message.hasStartingSubtitleRendition(),
                () -> subtitle(message.getStartingSubtitleRendition())))
        .burnedInSubtitleTrackPosition(
            optionalInt(
                message.hasBurnedInSubtitleTrackPosition(),
                message.getBurnedInSubtitleTrackPosition()))
        .build();
  }

  private static PlaybackSessionProto.DirectPlayDelivery directPlay(
      StreamSessionDetails.DirectPlay directPlay) {
    var message =
        PlaybackSessionProto.DirectPlayDelivery.newBuilder()
            .setSourceContainer(
                toProtobuf(
                    directPlay.sourceContainer(), PlaybackSessionProto.SourceContainer.class))
            .addAllAudioTracks(each(directPlay.audioTracks(), PlaybackSessionMessages::audioTrack));
    directPlay.audioTrackPosition().ifPresent(message::setAudioTrackPosition);
    return message.build();
  }

  private static StreamSessionDetails.DirectPlay directPlay(
      PlaybackSessionProto.DirectPlayDelivery message) {
    return StreamSessionDetails.DirectPlay.builder()
        .sourceContainer(requiredFromProtobuf(message.getSourceContainer(), SourceContainer.class))
        .audioTrackPosition(
            optionalInt(message.hasAudioTrackPosition(), message.getAudioTrackPosition()))
        .audioTracks(each(message.getAudioTracksList(), PlaybackSessionMessages::audioTrack))
        .build();
  }

  private static PlaybackSessionProto.SubtitleTrack subtitle(
      StreamSessionDetails.SubtitleTrack track) {
    var message =
        PlaybackSessionProto.SubtitleTrack.newBuilder()
            .setNumber(track.number())
            .setPosition(track.position())
            .setName(track.name())
            .setForced(track.forced());
    track.language().ifPresent(message::setLanguage);
    track
        .originalDocument()
        .ifPresent(format ->
            message.setOriginalDocument(
                toProtobuf(format, PlaybackSessionProto.OriginalDocumentFormat.class)));
    return message.build();
  }

  private static StreamSessionDetails.SubtitleTrack subtitle(
      PlaybackSessionProto.SubtitleTrack message) {
    return StreamSessionDetails.SubtitleTrack.builder()
        .number(message.getNumber())
        .position(message.getPosition())
        .name(message.getName())
        .language(optional(message.hasLanguage(), message::getLanguage))
        .forced(message.getForced())
        .originalDocument(fromProtobuf(message.getOriginalDocument(), OriginalDocumentFormat.class))
        .build();
  }

  private static PlaybackSessionProto.ImageSubtitleTrack imageTrack(ImageSubtitleTrack track) {
    var message =
        PlaybackSessionProto.ImageSubtitleTrack.newBuilder()
            .setPosition(track.position())
            .setName(track.name())
            .setFormat(toProtobuf(track.format(), PlaybackSessionProto.ImageSubtitleFormat.class))
            .setForced(track.forced())
            .setHearingImpaired(track.hearingImpaired());
    track.language().ifPresent(message::setLanguage);
    return message.build();
  }

  private static ImageSubtitleTrack imageTrack(PlaybackSessionProto.ImageSubtitleTrack message) {
    return ImageSubtitleTrack.builder()
        .position(message.getPosition())
        .name(message.getName())
        .format(requiredFromProtobuf(message.getFormat(), ImageSubtitleFormat.class))
        .language(optional(message.hasLanguage(), message::getLanguage))
        .forced(message.getForced())
        .hearingImpaired(message.getHearingImpaired())
        .build();
  }

  private static PlaybackSessionProto.ReplacementSubtitleTrack replacementTrack(
      StreamSessionDetails.ReplacementSubtitleTrack track) {
    var message =
        PlaybackSessionProto.ReplacementSubtitleTrack.newBuilder()
            .setPosition(track.position())
            .setName(track.name())
            .setForced(track.forced())
            .setPreferred(track.preferred());
    track.language().ifPresent(message::setLanguage);
    return message.build();
  }

  private static StreamSessionDetails.ReplacementSubtitleTrack replacement(
      PlaybackSessionProto.ReplacementSubtitleTrack message) {
    return StreamSessionDetails.ReplacementSubtitleTrack.builder()
        .position(message.getPosition())
        .name(message.getName())
        .language(optional(message.hasLanguage(), message::getLanguage))
        .forced(message.getForced())
        .preferred(message.getPreferred())
        .build();
  }

  private static PlaybackSessionProto.ReplacementAudioTrack replacementAudio(
      ReplacementAudioTrack track) {
    var message =
        PlaybackSessionProto.ReplacementAudioTrack.newBuilder()
            .setPosition(track.position())
            .setName(track.name())
            .setMediaEnd(duration(track.mediaEnd()));
    track.languageTag().ifPresent(message::setLanguageTag);
    return message.build();
  }

  private static ReplacementAudioTrack replacementAudio(
      PlaybackSessionProto.ReplacementAudioTrack message) {
    return ReplacementAudioTrack.builder()
        .position(message.getPosition())
        .name(message.getName())
        .languageTag(optional(message.hasLanguageTag(), message::getLanguageTag))
        .mediaEnd(duration(message.getMediaEnd()))
        .build();
  }

  private static PlaybackSessionProto.AudioTrack audioTrack(StreamSessionDetails.AudioTrack track) {
    var message = PlaybackSessionProto.AudioTrack.newBuilder();
    track.language().ifPresent(message::setLanguage);
    track.title().ifPresent(message::setTitle);
    return message.build();
  }

  private static StreamSessionDetails.AudioTrack audioTrack(
      PlaybackSessionProto.AudioTrack message) {
    return new StreamSessionDetails.AudioTrack(
        optional(message.hasLanguage(), message::getLanguage),
        optional(message.hasTitle(), message::getTitle));
  }

  private static PlaybackSessionProto.AudioSelection audioSelection(
      StreamSessionDetails.AudioSelection selection) {
    var message =
        PlaybackSessionProto.AudioSelection.newBuilder()
            .setPosition(selection.position())
            .setChosenByViewer(selection.chosenByViewer());
    selection.renditionName().ifPresent(message::setRenditionName);
    return message.build();
  }

  private static StreamSessionDetails.AudioSelection audioSelection(
      PlaybackSessionProto.AudioSelection message) {
    return new StreamSessionDetails.AudioSelection(
        message.getPosition(),
        message.getChosenByViewer(),
        optional(message.hasRenditionName(), message::getRenditionName));
  }

  private static PlaybackSessionProto.PgsDocument pgsDocument(PgsDocument document) {
    return PlaybackSessionProto.PgsDocument.newBuilder()
        .setTrackNumber(document.trackNumber())
        .setPosition(document.position())
        .build();
  }

  private static PgsDocument pgsDocument(PlaybackSessionProto.PgsDocument message) {
    return new PgsDocument(message.getTrackNumber(), message.getPosition());
  }

  private static PlaybackSessionProto.Font font(StreamSessionDetails.Font font) {
    var message = PlaybackSessionProto.Font.newBuilder().setStreamIndex(font.streamIndex());
    font.fileName().ifPresent(message::setFileName);
    font.mediaType().ifPresent(message::setMediaType);
    return message.build();
  }

  private static StreamSessionDetails.Font font(PlaybackSessionProto.Font message) {
    return new StreamSessionDetails.Font(
        message.getStreamIndex(),
        optional(message.hasFileName(), message::getFileName),
        optional(message.hasMediaType(), message::getMediaType));
  }

  private static PlaybackSessionProto.VideoQuality quality(VideoQuality quality) {
    return toProtobuf(quality, PlaybackSessionProto.VideoQuality.class);
  }

  private static VideoQuality quality(PlaybackSessionProto.VideoQuality quality) {
    return requiredFromProtobuf(quality, VideoQuality.class);
  }

  // A media end, a start position and a normal end are never negative, so their seconds and
  // nanoseconds share a sign as protobuf's Duration requires.
  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static com.google.protobuf.Duration duration(Duration duration) {
    return com.google.protobuf.Duration.newBuilder()
        .setSeconds(duration.getSeconds())
        .setNanos(duration.getNano())
        .build();
  }

  @SuppressWarnings("checkstyle:fullyQualifiedName")
  private static Duration duration(com.google.protobuf.Duration duration) {
    return Duration.ofSeconds(duration.getSeconds(), duration.getNanos());
  }

  private static <T, R> List<R> each(List<T> values, Function<T, R> mapping) {
    return values.stream().map(mapping).toList();
  }

  private static <T> Optional<T> optional(boolean present, Supplier<T> value) {
    return present ? Optional.of(value.get()) : Optional.empty();
  }

  private static <T> T required(boolean present, Supplier<T> value, String what) {
    return optional(present, value).orElseThrow(() -> missing(what));
  }

  private static String nonBlank(String value, String what) {
    if (value.isBlank()) {
      throw missing(what);
    }

    return value;
  }

  private static OptionalInt optionalInt(boolean present, int value) {
    return present ? OptionalInt.of(value) : OptionalInt.empty();
  }

  private static IllegalArgumentException missing(String what) {
    return new IllegalArgumentException("The message leaves out the " + what);
  }

  private static IllegalArgumentException unknown(String what) {
    return new IllegalArgumentException("The message names no known " + what);
  }
}
