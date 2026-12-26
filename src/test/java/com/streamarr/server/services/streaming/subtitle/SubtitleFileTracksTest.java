package com.streamarr.server.services.streaming.subtitle;

import static com.streamarr.server.fixtures.PlaybackLanguagePreferencesFixture.noLanguagePreferences;
import static com.streamarr.server.fixtures.PlaybackProbeServiceFixture.playbackProbeServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.acceptedPlayback;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.playbackServiceBuilder;
import static com.streamarr.server.fixtures.PlaybackSessionFixture.startPlaybackBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.createStreamSessionCommandBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultLadderSessionBuilder;
import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.fixtures.StreamSessionServiceFixture.streamSessionServiceBuilder;
import static com.streamarr.server.support.HlsPlaylistLines.streamUrlQuery;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.MediaProbe;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.SubtitleRendition;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleTrackSource;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fakes.FakeMediaFileRepository;
import com.streamarr.server.fakes.FakePlaybackAuthorityGate;
import com.streamarr.server.fakes.FakeRuntimeStreamSessionRegistry;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionRepository;
import com.streamarr.server.fakes.FakeSubtitleExtractionScheduler;
import com.streamarr.server.fakes.FakeSubtitleExtractor;
import com.streamarr.server.fakes.FakeTranscodeExecutor;
import com.streamarr.server.fixtures.ProbeFixture;
import com.streamarr.server.fixtures.StreamingRigFixture;
import com.streamarr.server.fixtures.SubtitleAttemptFixture;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.properties.SubtitleProperties;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.probe.PersistedProbeReader;
import com.streamarr.server.services.streaming.SubtitleTrackChoice;
import com.streamarr.server.services.streaming.decision.QualityLadderService;
import com.streamarr.server.services.streaming.decision.TranscodeDecisionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatAttempt;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionService;
import com.streamarr.server.services.streaming.playbacksession.PlaybackSessionSnapshot;
import com.streamarr.server.services.streaming.playbacksession.ReplacementSubtitleTracks;
import com.streamarr.server.services.streaming.playbacksession.SubtitleTrackSwitcher;
import com.streamarr.server.services.streaming.playbacksession.SwitchPlaybackSubtitleTrackCommand;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.streamsession.StreamSessionService;
import com.streamarr.server.services.subtitle.SubtitleAttemptFile;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttempt;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import com.streamarr.server.services.subtitle.SubtitleExtractionExecution;
import com.streamarr.server.services.subtitle.SubtitleExtractionInputsReader;
import com.streamarr.server.services.subtitle.SubtitleExtractionReader;
import com.streamarr.server.services.subtitle.SubtitleExtractionRequester;
import com.streamarr.server.services.subtitle.SubtitleExtractionResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Issue #60's subtitle files beside a media file, from the media file's folder through the
 * extraction to a stream session's renditions and WebVTT segments. The fake worker writes each
 * track's WebVTT document as one cue from 1 s to 2 s that holds the text of the track's source.
 */
@Tag("UnitTest")
@DisplayName("Subtitle File Tracks Tests")
class SubtitleFileTracksTest {

  private static final StreamingProperties PROPERTIES =
      StreamingProperties.builder()
          .targetSegmentDuration(Duration.ofSeconds(6))
          .sessionTimeout(Duration.ofSeconds(60))
          .build();
  private static final Duration MEDIA_DURATION = Duration.ofSeconds(18);
  private static final String TOKEN = "playback-token";
  private static final String IN_FILE_TEXT = "A line of the English stream inside the media file";

  @TempDir private Path folder;
  @TempDir private Path storagePath;

  private final FakeMediaFileContainerInfoRepository probes =
      new FakeMediaFileContainerInfoRepository();
  private final FakeSubtitleExtractionRepository extractions =
      new FakeSubtitleExtractionRepository();
  private final FakeSubtitleExtractor extractor = new FakeSubtitleExtractor();
  private final FakeMediaFileRepository mediaFiles = new FakeMediaFileRepository();
  private final FakeTranscodeExecutor workers = new FakeTranscodeExecutor();
  private final HlsPlaylistService playlists =
      new HlsPlaylistService(PROPERTIES, UploadBudgetFixture.OFF);
  private SubtitleDocumentStore documents;
  private SubtitleSegments segments;
  private StoredSubtitleRenditions renditions;
  private SubtitleExtractionExecution execution;
  private SubtitleExtractionRequester requester;
  private StreamSessionService streaming;
  private PlaybackSessionService playback;
  private SubtitleTrackSwitcher switcher;
  private MediaFile mediaFile;
  private MediaProbe probe;

  @BeforeEach
  void setUp() throws IOException {
    documents =
        new SubtitleDocumentStore(
            new SubtitleProperties(storagePath.toString(), Duration.ofHours(1)),
            new FakeServerSettingsRepository());
    segments = new SubtitleSegments(documents, PROPERTIES);
    var reader = new SubtitleExtractionReader(extractions, documents, new SimpleMeterRegistry());
    renditions = new StoredSubtitleRenditions(reader);
    var inputs =
        new SubtitleExtractionInputsReader(
            new PersistedProbeReader(probes), FileSystems.getDefault());
    execution =
        SubtitleExtractionExecution.builder()
            .inputs(inputs)
            .extractor(extractor)
            .store(documents)
            .repository(extractions)
            .fileSystem(FileSystems.getDefault())
            .build();
    requester =
        SubtitleExtractionRequester.builder()
            .inputs(inputs)
            .extractions(reader)
            .requests(new FakeSubtitleExtractionScheduler())
            .build();
    extractor.answerWith(this::reportEveryTrackWithTheTextOfItsSource);
    probeMovie();
    streaming = streaming();
    playback = playbackServiceBuilder(streaming).build();
    switcher =
        new SubtitleTrackSwitcher(playback, new ReplacementSubtitleTracks(renditions, mediaFiles));
  }

  @Test
  @DisplayName(
      "Should list each subtitle file beside the media file as a rendition after the file's own"
          + " text track when the extraction reads it")
  void shouldListEachSubtitleFileAsARenditionAfterTheFilesOwnTextTrackWhenTheExtractionReadsIt() {
    write("Movie.srt", "A line of the file named with the base name alone");
    write("Movie.eng.forced.srt", "A forced line");
    write("Other.en.srt", "A line of another media file");

    extract();
    var session = sessionStartingNow();

    assertThat(subtitleRenditionLines(playlists.generateMultivariantPlaylist(session, TOKEN)))
        .containsExactly(
            "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"English · SRT\","
                + "LANGUAGE=\"en\",AUTOSELECT=NO,URI=\"subtitles/0/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"",
            "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"English Forced · SRT\","
                + "LANGUAGE=\"en\",FORCED=YES,AUTOSELECT=YES,"
                + "URI=\"subtitles/1/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"",
            "#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"subs\",NAME=\"Unknown · SRT\","
                + "AUTOSELECT=NO,URI=\"subtitles/2/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"");
    assertThat(session.getSubtitles().renditions())
        .extracting(SubtitleRendition::position)
        .containsExactly(0, 1, 2);
    assertThat(segmentText(session, 1)).contains("A forced line");
    assertThat(segmentText(session, 2))
        .contains("A line of the file named with the base name alone");
  }

  @Test
  @DisplayName(
      "Should name a subtitle file's rendition by the title, flags and language that its name"
          + " gives")
  void shouldNameASubtitleFilesRenditionByTheTitleFlagsAndLanguageThatItsNameGives() {
    write("Movie.en.sdh.srt", "A line for viewers who are deaf or hard of hearing");
    write("Movie.Commentary.en.srt", "A line of the director's commentary");
    write("Movie.default.fr.srt", "Une ligne");

    extract();
    var session = sessionStartingNow();

    assertThat(session.getSubtitles().renditions())
        .extracting(rendition -> rendition.name().name())
        .containsExactly("English · SRT", "Commentary · SRT", "French · SRT", "English SDH · SRT");
    assertThat(subtitleRenditionLines(playlists.generateMultivariantPlaylist(session, TOKEN)))
        .last(InstanceOfAssertFactories.STRING)
        .contains(
            "CHARACTERISTICS=\"public.accessibility.transcribes-spoken-dialog,"
                + "public.accessibility.describes-music-and-sound\"");
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "Movie.ckb.srt, Central Kurdish · SRT, ckb",
    "Movie.ckb_IQ.srt, Central Kurdish (Iraq) · SRT, ckb-IQ"
  })
  @DisplayName(
      "Should give a subtitle file's rendition the language its name gives when the language"
          + " table lacks it")
  void shouldGiveASubtitleFilesRenditionTheLanguageItsNameGivesWhenTheLanguageTableLacksIt(
      String subtitleFile, String renditionName, String languageTag) {
    write(subtitleFile, "A line in Central Kurdish");

    extract();
    var session = sessionStartingNow();

    assertThat(session.getSubtitles().renditions())
        .last()
        .extracting(rendition -> rendition.name().name(), SubtitleRendition::languageTag)
        .containsExactly(renditionName, Optional.of(languageTag));
  }

  @Test
  @DisplayName(
      "Should list a new subtitle file from the next extraction when it appears after the stored"
          + " extraction")
  void shouldListANewSubtitleFileFromTheNextExtractionWhenItAppearsAfterTheStoredExtraction() {
    extract();
    write("Movie.fr.srt", "Une ligne");

    var beforeTheNextExtraction = sessionStartingNow();
    var needed = requestIfNeeded();
    extract();
    var afterTheNextExtraction = sessionStartingNow();

    assertThat(needed).isTrue();
    assertThat(trackNumbersOf(beforeTheNextExtraction)).containsExactly(0);
    assertThat(trackNumbersOf(afterTheNextExtraction)).containsExactly(0, 1);
    assertThat(segmentText(afterTheNextExtraction, 1)).contains("Une ligne");
  }

  @Test
  @DisplayName(
      "Should serve a changed subtitle file's earlier text until the next extraction when the file"
          + " changes after the stored extraction")
  void shouldServeAChangedSubtitleFilesEarlierTextUntilTheNextExtractionWhenTheFileChanges() {
    write("Movie.en.srt", "The first text");
    extract();
    var earlier = sessionStartingNow();
    write("Movie.en.srt", "The text that replaced the first");

    var beforeTheNextExtraction = sessionStartingNow();
    var needed = requestIfNeeded();
    extract();
    var afterTheNextExtraction = sessionStartingNow();

    assertThat(needed).isTrue();
    assertThat(segmentText(beforeTheNextExtraction, 1)).contains("The first text");
    assertThat(segmentText(afterTheNextExtraction, 1)).contains("The text that replaced the first");
    assertThat(segmentText(earlier, 1)).contains("The first text");
  }

  @Test
  @DisplayName(
      "Should serve a deleted subtitle file's track from the server's documents until the next"
          + " extraction leaves it out when the file disappears after the stored extraction")
  void shouldServeADeletedSubtitleFilesTrackUntilTheNextExtractionLeavesItOut() throws IOException {
    write("Movie.en.srt", "A line of the deleted file");
    extract();
    var earlier = sessionStartingNow();
    Files.delete(folder.resolve("Movie.en.srt"));

    var beforeTheNextExtraction = sessionStartingNow();
    var needed = requestIfNeeded();
    extract();
    var afterTheNextExtraction = sessionStartingNow();

    assertThat(needed).isTrue();
    assertThat(trackNumbersOf(beforeTheNextExtraction)).containsExactly(0, 1);
    assertThat(segmentText(beforeTheNextExtraction, 1)).contains("A line of the deleted file");
    assertThat(trackNumbersOf(afterTheNextExtraction)).containsExactly(0);
    assertThat(segmentText(earlier, 1)).contains("A line of the deleted file");
  }

  @Test
  @DisplayName(
      "Should start a stream session on a subtitle file's rendition when the command chooses the"
          + " subtitle file's position")
  void shouldStartAStreamSessionOnASubtitleFilesRenditionWhenTheCommandChoosesItsPosition() {
    write("Movie.fr.srt", "Une ligne");
    extract();

    var session =
        accepted(
            streaming.createSession(
                createStreamSessionCommandBuilder(mediaFile.getId(), UUID.randomUUID())
                    .subtitleTrackChoice(new SubtitleTrackChoice.AtPosition(1))
                    .build()));

    assertThat(session.getStartingSubtitleRendition())
        .get()
        .extracting(SubtitleRendition::position, rendition -> rendition.name().name())
        .containsExactly(1, "French · SRT");
  }

  @Test
  @DisplayName(
      "Should replace the stream session with one that starts on a subtitle file's rendition when"
          + " the viewer switches to it after its extraction finished")
  void shouldReplaceTheStreamSessionWithOneOnASubtitleFilesRenditionWhenTheViewerSwitchesToIt() {
    var command = startPlaybackBuilder().mediaFileId(mediaFile.getId()).build();
    var started = acceptedPlayback(playback.start(command));
    write("Movie.fr.srt", "Une ligne");
    extract();

    var switched =
        switcher.switchSubtitleTrack(
            SwitchPlaybackSubtitleTrackCommand.builder()
                .playbackSessionId(started.playbackSessionId())
                .streamSessionId(started.currentFormatAttempt().streamSessionId())
                .identity(command.identity())
                .subtitleTrackPosition(OptionalInt.of(1))
                .position(Duration.ofSeconds(4))
                .build());

    var replacement = streamSessionOf(accepted(switched));
    assertThat(replacement.getStreamSessionId())
        .isNotEqualTo(started.currentFormatAttempt().streamSessionId());
    assertThat(replacement.getStartingSubtitleRendition())
        .get()
        .extracting(SubtitleRendition::position, rendition -> rendition.name().name())
        .containsExactly(1, "French · SRT");
  }

  // Movie.mkv in the folder, probed with video, English AAC audio and an English SubRip stream.
  private void probeMovie() throws IOException {
    var moviePath = Files.writeString(folder.resolve("Movie.mkv"), "media bytes");
    var snapshot =
        SourceFileSnapshot.of(Files.readAttributes(moviePath, BasicFileAttributes.class));
    mediaFile =
        MediaFile.builder()
            .filepathUri(FilepathCodec.encode(moviePath))
            .filename("Movie.mkv")
            .status(MediaFileStatus.MATCHED)
            .size(snapshot.size())
            .build();
    mediaFile.setId(UUID.randomUUID());
    mediaFiles.save(mediaFile);
    var timeline =
        defaultProbeBuilder()
            .duration(MEDIA_DURATION)
            .keyframes(ProbeFixture.keyframesEvery(Duration.ofSeconds(2), MEDIA_DURATION))
            .sourceSnapshot(Optional.of(snapshot))
            .build();
    var streams = new ArrayList<>(List.of(ProbeFixture.videoStreamBuilder(timeline).build()));
    streams.add(
        ProbeFixture.audioStreamBuilder("aac")
            .index(1)
            .channels(OptionalInt.of(2))
            .language(Optional.of("eng"))
            .build());
    streams.add(
        StreamInfo.builder()
            .index(2)
            .codecType("subtitle")
            .codec(Optional.of("subrip"))
            .language(Optional.of("eng"))
            .build());
    probe = timeline.toBuilder().streams(streams).build();
    assertThat(
            probes.publish(
                ProbePublication.builder()
                    .mediaFileId(mediaFile.getId())
                    .snapshot(snapshot)
                    .probeVersion(ProbeVersion.CURRENT)
                    .outcome(ProbeFixture.completeProbe(probe))
                    .build()))
        .isTrue();
    extractions.storeProbeOutcome(mediaFile.getId(), snapshot);
  }

  private void write(String fileName, String text) {
    try {
      Files.writeString(folder.resolve(fileName), text);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void extract() {
    assertThat(execution.execute(extractionRequest()))
        .isEqualTo(new SubtitleExtractionResult.Completed());
  }

  private boolean requestIfNeeded() {
    return requester.requestIfNeeded(
        mediaFile.getId(), mediaFile.getFilepathUri(), SubtitleExtractionPriority.PROBED);
  }

  private SubtitleExtractionTaskRequest extractionRequest() {
    return SubtitleExtractionTaskRequest.builder()
        .mediaFileId(mediaFile.getId())
        .filepathUri(mediaFile.getFilepathUri())
        .snapshot(probe.sourceSnapshot().orElseThrow())
        .build();
  }

  private Optional<SubtitleExtractionAttemptEnd> reportEveryTrackWithTheTextOfItsSource(
      SubtitleExtractionAttempt attempt) {
    attempt.inputs().tracks().forEach(track -> writeDocument(attempt, track));
    return Optional.of(SubtitleAttemptFixture.reportingEveryTrackExtracted(attempt));
  }

  private void writeDocument(SubtitleExtractionAttempt attempt, SubtitleExtractionTrack track) {
    var document = "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n" + textOf(track.source()) + "\n";
    try (var output =
        documents.create(
            attempt.folder(), new SubtitleAttemptFile.WebVttDocument(track.trackNumber()))) {
      output.write(document.getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String textOf(SubtitleTrackSource source) {
    return switch (source) {
      case SubtitleTrackSource.InFileStream _,
          SubtitleTrackSource.InFilePgsStream _,
          SubtitleTrackSource.VideoStreamCaptions _ ->
          IN_FILE_TEXT;
      case SubtitleTrackSource.SubtitleFile(var uri) -> readText(uri.toString());
    };
  }

  private static String readText(String filepathUri) {
    try {
      return Files.readString(FilepathCodec.decode(filepathUri));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private StreamSession sessionStartingNow() {
    return defaultLadderSessionBuilder()
        .mediaFileId(mediaFile.getId())
        .mediaProbe(probe)
        .subtitles(renditions.subtitlesOf(mediaFile, probe))
        .build();
  }

  // Every cue lies from 1 s to 2 s, inside the first segment. Empty when the session serves none.
  private String segmentText(StreamSession session, int trackNumber) {
    return segments.segment(session, trackNumber, 0).orElse("");
  }

  private static StreamSession streamSessionOf(PlaybackSessionSnapshot snapshot) {
    return ((PlaybackFormatAttempt.Ready) snapshot.currentFormatAttempt()).session();
  }

  private StreamSessionService streaming() {
    var segmentStore = new FakeSegmentStore();
    var registry = new FakeRuntimeStreamSessionRegistry();
    var meters = new SimpleMeterRegistry();
    var rig =
        StreamingRigFixture.streamingRigBuilder()
            .transcodeExecutor(workers)
            .segmentStore(segmentStore)
            .properties(PROPERTIES)
            .runtimeRegistry(registry)
            .heldRequests(workers.heldSegmentRequests())
            .build();
    return streamSessionServiceBuilder()
        .mediaFileRepository(mediaFiles)
        .connectedWorkers(workers)
        .segmentStore(segmentStore)
        .playbackProbeService(playbackProbeServiceBuilder(probes).build())
        .transcodeDecisionService(new TranscodeDecisionService(PROPERTIES, meters))
        .qualityLadderService(new QualityLadderService())
        .properties(PROPERTIES)
        .authorityGate(new FakePlaybackAuthorityGate())
        .runtimeRegistry(registry)
        .producerLifecycle(rig.lifecycle())
        .deliveryCoordinator(rig.coordinator())
        .unservedSegments(rig.unservedSegments())
        .meterRegistry(meters)
        .sessionMedia(new SessionMediaChooser(noLanguagePreferences(), renditions))
        .build();
  }

  private static List<Integer> trackNumbersOf(StreamSession session) {
    return session.getSubtitles().renditions().stream()
        .map(SubtitleRendition::trackNumber)
        .toList();
  }

  private static List<String> subtitleRenditionLines(String multivariant) {
    return multivariant
        .lines()
        .filter(line -> line.startsWith("#EXT-X-MEDIA:TYPE=SUBTITLES"))
        .toList();
  }
}
