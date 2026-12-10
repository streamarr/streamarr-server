package com.streamarr.server.services.subtitle;

import static com.streamarr.server.fixtures.SubtitleExtractionFixture.captionTrack;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.inFileTrack;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.pgsTrack;
import static com.streamarr.server.fixtures.SubtitleExtractionFixture.subtitleFileTrack;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.audioStream;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probedWith;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.probedWithVideo;
import static com.streamarr.server.fixtures.SubtitleProbeFixture.subtitleStream;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.media.ProbeVersion;
import com.streamarr.server.domain.media.SourceFileSnapshot;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.ProbeOutcome;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.subtitle.SubtitleExtractionInputs;
import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.domain.subtitle.SubtitleExtractionVersion;
import com.streamarr.server.domain.task.ProbePublication;
import com.streamarr.server.fakes.FakeMediaFileContainerInfoRepository;
import com.streamarr.server.fixtures.SubtitleExtractionFixture;
import com.streamarr.server.fixtures.SubtitleProbeFixture;
import com.streamarr.server.services.filepath.FilepathCodec;
import com.streamarr.server.services.probe.PersistedProbeReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Subtitle extraction inputs reader")
class SubtitleExtractionInputsReaderTest {

  private static final SourceFileSnapshot SNAPSHOT = SubtitleExtractionFixture.SNAPSHOT;
  private static final String FILEPATH_URI = "file:///library/Movie%20(2026)/Movie%20(2026).mkv";
  private static final String CUE = "1\n00:00:01,000 --> 00:00:02,000\nA line\n";

  @TempDir private Path folder;

  private final UUID mediaFileId = UUID.randomUUID();
  private final FakeMediaFileContainerInfoRepository outcomes =
      new FakeMediaFileContainerInfoRepository();
  private final SubtitleExtractionInputsReader reader =
      new SubtitleExtractionInputsReader(
          new PersistedProbeReader(outcomes), FileSystems.getDefault());

  @Test
  @DisplayName(
      "Should read each text subtitle stream as a track numbered in stream order when the stored"
          + " outcome lists them")
  void
      shouldReadEachTextSubtitleStreamAsATrackNumberedInStreamOrderWhenTheStoredOutcomeListsThem() {
    outcomes.publish(
        probedWith(
            mediaFileId,
            SNAPSHOT,
            subtitleStream(2, "subrip", "eng"),
            subtitleStream(3, "dvb_subtitle", "eng"),
            subtitleStream(4, "ass", "ara"),
            subtitleStream(5, "webvtt", null),
            subtitleStream(6, "mov_text", "heb"),
            subtitleStream(7, "ssa", "und"),
            subtitleStream(8, "dvd_subtitle", "fra")));

    var inputs = reader.inputsOf(mediaFileId, FILEPATH_URI);

    assertThat(inputs)
        .contains(
            SubtitleExtractionInputs.builder()
                .snapshot(SNAPSHOT)
                .extractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES)
                .tracks(
                    List.of(
                        inFileTrack(0, 2).languageTag(Optional.of("en")).build(),
                        inFileTrack(1, 4).languageTag(Optional.of("ar")).rightToLeft(true).build(),
                        inFileTrack(2, 5).build(),
                        inFileTrack(3, 6).languageTag(Optional.of("he")).rightToLeft(true).build(),
                        inFileTrack(4, 7).build()))
                .build());
  }

  @Test
  @DisplayName(
      "Should number the tracks in stream order when the stored outcome lists them unordered")
  void shouldNumberTheTracksInStreamOrderWhenTheStoredOutcomeListsThemUnordered() {
    outcomes.publish(
        probedWith(
            mediaFileId,
            SNAPSHOT,
            subtitleStream(5, "subrip", "eng"),
            subtitleStream(3, "ass", "fre")));

    var inputs = reader.inputsOf(mediaFileId, FILEPATH_URI);

    assertThat(inputs)
        .map(SubtitleExtractionInputs::tracks)
        .contains(
            List.of(
                inFileTrack(0, 3).languageTag(Optional.of("fr")).build(),
                inFileTrack(1, 5).languageTag(Optional.of("en")).build()));
  }

  @Test
  @DisplayName(
      "Should list the video stream's captions after the text streams and before the subtitle"
          + " files at extraction version 2 when the probe found caption data")
  void shouldListTheCaptionsBetweenTheTextStreamsAndTheSubtitleFilesWhenTheProbeFoundCaptionData()
      throws IOException {
    var mediaFile = write("Movie.mkv");
    var french = write("Movie.fr.srt");
    outcomes.publish(
        probedWithVideo(
                mediaFileId,
                captionedVideo().language(Optional.of("eng")).build(),
                audioStream(1, "fre").build(),
                subtitleStream(2, "subrip", "ger"))
            .build());

    var inputs = reader.inputsOf(mediaFileId, FilepathCodec.encode(mediaFile));

    assertThat(inputs)
        .contains(
            SubtitleExtractionInputs.builder()
                .snapshot(SNAPSHOT)
                .extractionVersion(SubtitleExtractionVersion.CAPTIONS)
                .tracks(
                    List.of(
                        inFileTrack(0, 2).languageTag(Optional.of("de")).build(),
                        captionTrack(1, 0).languageTag(Optional.of("en")).build(),
                        subtitleFileTrack(2, french).languageTag(Optional.of("fr")).build()))
                .subtitleFileSnapshots(Map.of(uriOf(french), snapshotOf(french)))
                .build());
  }

  // A PGS track has no lines to wrap, so an Arabic one is not right to left.
  @Test
  @DisplayName(
      "Should number each PGS stream among the text streams in stream order at extraction version"
          + " 3 when the stored outcome lists one")
  void
      shouldNumberEachPgsStreamAmongTheTextStreamsInStreamOrderAtExtractionVersion3WhenTheStoredOutcomeListsOne() {
    outcomes.publish(
        probedWith(
            mediaFileId,
            SNAPSHOT,
            subtitleStream(2, "subrip", "eng"),
            subtitleStream(3, "hdmv_pgs_subtitle", "eng"),
            subtitleStream(4, "dvd_subtitle", "fra"),
            subtitleStream(5, "hdmv_pgs_subtitle", "ara"),
            subtitleStream(6, "ass", "fre")));

    var inputs = reader.inputsOf(mediaFileId, FILEPATH_URI);

    assertThat(inputs)
        .contains(
            SubtitleExtractionInputs.builder()
                .snapshot(SNAPSHOT)
                .extractionVersion(SubtitleExtractionVersion.PGS_TRACKS)
                .tracks(
                    List.of(
                        inFileTrack(0, 2).languageTag(Optional.of("en")).build(),
                        pgsTrack(1, 3).languageTag(Optional.of("en")).build(),
                        pgsTrack(2, 5).languageTag(Optional.of("ar")).build(),
                        inFileTrack(3, 6).languageTag(Optional.of("fr")).build()))
                .build());
  }

  @Test
  @DisplayName(
      "Should list the video stream's captions last at extraction version 3 when the file also"
          + " holds a PGS stream")
  void shouldListTheVideoStreamsCaptionsLastAtExtractionVersion3WhenTheFileAlsoHoldsAPgsStream() {
    outcomes.publish(
        probedWithVideo(
                mediaFileId,
                captionedVideo().language(Optional.of("eng")).build(),
                subtitleStream(2, "hdmv_pgs_subtitle", "ger"))
            .build());

    var inputs = reader.inputsOf(mediaFileId, FILEPATH_URI);

    assertThat(inputs)
        .contains(
            SubtitleExtractionInputs.builder()
                .snapshot(SNAPSHOT)
                .extractionVersion(SubtitleExtractionVersion.PGS_TRACKS)
                .tracks(
                    List.of(
                        pgsTrack(0, 2).languageTag(Optional.of("de")).build(),
                        captionTrack(1, 0).languageTag(Optional.of("en")).build()))
                .build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("untaggedCaptionLanguages")
  @DisplayName(
      "Should give a caption track the default or first audio language when the video stream has"
          + " none")
  void shouldGiveACaptionTrackTheDefaultOrFirstAudioLanguageWhenTheVideoStreamHasNone(
      String description, List<StreamInfo> audioStreams, Optional<String> languageTag) {
    outcomes.publish(
        probedWithVideo(
                mediaFileId, captionedVideo().build(), audioStreams.toArray(StreamInfo[]::new))
            .build());

    var inputs = reader.inputsOf(mediaFileId, FILEPATH_URI);

    assertThat(inputs)
        .map(SubtitleExtractionInputs::tracks)
        .contains(List.of(captionTrack(0, 0).languageTag(languageTag).build()));
  }

  static Stream<Arguments> untaggedCaptionLanguages() {
    return Stream.of(
        Arguments.of(
            "the default audio stream",
            List.of(audioStream(1, "fre").build(), audioStream(2, "spa").isDefault(true).build()),
            Optional.of("es")),
        Arguments.of(
            "the first audio stream when none is the default",
            List.of(audioStream(2, "spa").build(), audioStream(1, "fre").build()),
            Optional.of("fr")),
        Arguments.of("no audio stream", List.of(), Optional.empty()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("captionLanguagesTheTableDoesNotList")
  @DisplayName(
      "Should give a caption track the language that its stream names when the language table does"
          + " not list it")
  void shouldGiveACaptionTrackTheLanguageThatItsStreamNamesWhenTheLanguageTableDoesNotListIt(
      String description, StreamInfo video, StreamInfo audio) {
    outcomes.publish(probedWithVideo(mediaFileId, video, audio).build());

    var inputs = reader.inputsOf(mediaFileId, FILEPATH_URI);

    assertThat(inputs)
        .map(SubtitleExtractionInputs::tracks)
        .contains(List.of(captionTrack(0, 0).languageTag(Optional.of("fil")).build()));
  }

  static Stream<Arguments> captionLanguagesTheTableDoesNotList() {
    return Stream.of(
        Arguments.of(
            "a Filipino video stream beside English audio",
            captionedVideo().language(Optional.of("fil")).build(),
            audioStream(1, "eng").isDefault(true).build()),
        Arguments.of(
            "Filipino audio beside an untagged video stream",
            captionedVideo().build(),
            audioStream(1, "fil").build()));
  }

  @ParameterizedTest
  @EnumSource(
      value = Presence.class,
      names = {"ABSENT", "UNSPECIFIED"})
  @DisplayName(
      "Should keep extraction version 1 and list no caption track when the probe found no caption"
          + " data")
  void shouldKeepExtractionVersion1AndListNoCaptionTrackWhenTheProbeFoundNoCaptionData(
      Presence captionData) {
    outcomes.publish(
        probedWithVideo(
                mediaFileId,
                captionedVideo().captionData(captionData).build(),
                subtitleStream(2, "subrip", "eng"))
            .build());

    var inputs = reader.inputsOf(mediaFileId, FILEPATH_URI);

    assertThat(inputs)
        .contains(
            SubtitleExtractionInputs.builder()
                .snapshot(SNAPSHOT)
                .extractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES)
                .tracks(List.of(inFileTrack(0, 2).languageTag(Optional.of("en")).build()))
                .build());
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({
    "ara, true",
    "per, true",
    "heb, true",
    "kas, true",
    "ku-Arab, true",
    "ff-Adlm, true",
    "ar-Latn, false",
    "eng, false"
  })
  @DisplayName("Should mark a track right to left from the language tag that its stream carries")
  void shouldMarkATrackRightToLeftFromTheLanguageTagThatItsStreamCarries(
      String streamLanguage, boolean rightToLeft) {
    outcomes.publish(
        probedWith(mediaFileId, SNAPSHOT, subtitleStream(2, "subrip", streamLanguage)));

    var inputs = reader.inputsOf(mediaFileId, FILEPATH_URI);

    assertThat(inputs)
        .hasValueSatisfying(
            read ->
                assertThat(read.tracks())
                    .singleElement()
                    .extracting(SubtitleExtractionTrack::rightToLeft)
                    .isEqualTo(rightToLeft));
  }

  @ParameterizedTest(name = "{0} is right to left: {1}")
  @CsvSource({
    "Movie.ar.srt, true",
    "Movie.ckb.srt, true",
    "Movie.Central Kurdish.srt, true",
    "Movie.en.srt, false"
  })
  @DisplayName("Should mark a subtitle file's track right to left from the language its name gives")
  void shouldMarkASubtitleFilesTrackRightToLeftFromTheLanguageItsNameGives(
      String subtitleFile, boolean rightToLeft) throws IOException {
    var mediaFile = write("Movie.mkv");
    write(subtitleFile);
    outcomes.publish(probedWith(mediaFileId, SNAPSHOT));

    var inputs = reader.inputsOf(mediaFileId, FilepathCodec.encode(mediaFile));

    assertThat(inputs)
        .hasValueSatisfying(
            read ->
                assertThat(read.tracks())
                    .singleElement()
                    .extracting(SubtitleExtractionTrack::rightToLeft)
                    .isEqualTo(rightToLeft));
  }

  @Test
  @DisplayName(
      "Should read inputs without a track when the stored outcome lists only VobSub and DVB"
          + " subtitle streams")
  void shouldReadInputsWithoutATrackWhenTheStoredOutcomeListsOnlyVobSubAndDvbSubtitleStreams() {
    outcomes.publish(
        probedWith(
            mediaFileId,
            SNAPSHOT,
            subtitleStream(1, "dvd_subtitle", "eng"),
            subtitleStream(2, "dvb_subtitle", "ger")));

    var inputs = reader.inputsOf(mediaFileId, FILEPATH_URI);

    assertThat(inputs)
        .contains(
            SubtitleExtractionInputs.builder()
                .snapshot(SNAPSHOT)
                .extractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES)
                .tracks(List.of())
                .build());
  }

  @Test
  @DisplayName("Should read no inputs when the media file has no stored outcome")
  void shouldReadNoInputsWhenTheMediaFileHasNoStoredOutcome() {
    assertThat(reader.inputsOf(mediaFileId, FILEPATH_URI)).isEmpty();
  }

  @Test
  @DisplayName("Should read no inputs when the stored outcome is a failure")
  void shouldReadNoInputsWhenTheStoredOutcomeIsAFailure() {
    outcomes.publish(
        ProbePublication.builder()
            .mediaFileId(mediaFileId)
            .snapshot(SNAPSHOT)
            .probeVersion(ProbeVersion.CURRENT)
            .outcome(new ProbeOutcome.Failure(ProbeError.INVALID_MEDIA))
            .build());

    assertThat(reader.inputsOf(mediaFileId, FILEPATH_URI)).isEmpty();
  }

  @Test
  @DisplayName(
      "Should list each subtitle file beside the media file as a track after the text streams,"
          + " in the order of their names, when the folder holds them")
  void shouldListEachSubtitleFileAsATrackAfterTheTextStreamsInTheOrderOfTheirNames()
      throws IOException {
    var mediaFile = write("Movie.mkv");
    var plain = write("Movie.srt");
    var forced = write("Movie.eng.forced.srt");
    var arabic = write("Movie.ar.ass");
    write("Movie Extended.en.srt");
    write("Other.en.srt");
    write("Movie.en.sub");
    Files.createDirectory(folder.resolve("Movie.de.srt"));
    outcomes.publish(
        probedWith(
            mediaFileId,
            SNAPSHOT,
            subtitleStream(2, "subrip", "eng"),
            subtitleStream(4, "ass", "ara")));

    var inputs = reader.inputsOf(mediaFileId, FilepathCodec.encode(mediaFile));

    assertThat(inputs)
        .contains(
            SubtitleExtractionInputs.builder()
                .snapshot(SNAPSHOT)
                .extractionVersion(SubtitleExtractionVersion.TEXT_SUBTITLES)
                .tracks(
                    List.of(
                        inFileTrack(0, 2).languageTag(Optional.of("en")).build(),
                        inFileTrack(1, 4).languageTag(Optional.of("ar")).rightToLeft(true).build(),
                        subtitleFileTrack(2, arabic)
                            .languageTag(Optional.of("ar"))
                            .rightToLeft(true)
                            .build(),
                        subtitleFileTrack(3, forced).languageTag(Optional.of("en")).build(),
                        subtitleFileTrack(4, plain).build()))
                .subtitleFileSnapshots(
                    Map.of(
                        uriOf(arabic), snapshotOf(arabic),
                        uriOf(forced), snapshotOf(forced),
                        uriOf(plain), snapshotOf(plain)))
                .build());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("subtitleFileChanges")
  @DisplayName(
      "Should read inputs of another digest when a subtitle file beside the media file appears,"
          + " changes or disappears")
  void shouldReadInputsOfAnotherDigestWhenASubtitleFileBesideTheMediaFileChanges(
      SubtitleFileChange change) throws IOException {
    var mediaFile = write("Movie.mkv");
    write("Movie.en.srt");
    outcomes.publish(probedWith(mediaFileId, SNAPSHOT, subtitleStream(2, "subrip", "eng")));
    var before = reader.inputsOf(mediaFileId, FilepathCodec.encode(mediaFile)).orElseThrow();

    change.applyTo(folder);

    var after = reader.inputsOf(mediaFileId, FilepathCodec.encode(mediaFile)).orElseThrow();
    assertThat(after.digest()).isNotEqualTo(before.digest());
  }

  static Stream<Arguments> subtitleFileChanges() {
    return Stream.of(
        subtitleFileChange(
            "a subtitle file appears",
            folder -> Files.writeString(folder.resolve("Movie.fr.srt"), CUE)),
        subtitleFileChange(
            "a subtitle file's text changes",
            folder -> Files.writeString(folder.resolve("Movie.en.srt"), CUE + "A second line\n")),
        subtitleFileChange(
            "a subtitle file disappears", folder -> Files.delete(folder.resolve("Movie.en.srt"))));
  }

  @Test
  @DisplayName("Should leave out a subtitle file when it is a soft link")
  void shouldLeaveOutASubtitleFileWhenItIsASoftLink() throws IOException {
    var mediaFile = write("Movie.mkv");
    var elsewhere =
        Files.writeString(
            Files.createDirectory(folder.resolve("elsewhere")).resolve("Movie.en.srt"), CUE);
    Files.createSymbolicLink(folder.resolve("Movie.en.srt"), elsewhere);
    outcomes.publish(probedWith(mediaFileId, SNAPSHOT));

    var inputs = reader.inputsOf(mediaFileId, FilepathCodec.encode(mediaFile));

    assertThat(inputs).map(SubtitleExtractionInputs::tracks).contains(List.of());
  }

  @Test
  @DisplayName(
      "Should fail with an I/O error instead of listing no subtitle file when the media file's"
          + " folder cannot be read")
  void shouldFailWithAnIoErrorWhenTheMediaFilesFolderCannotBeRead() throws IOException {
    var loop = folder.resolve("loop");
    Files.createSymbolicLink(loop, Files.createSymbolicLink(folder.resolve("loop-other"), loop));
    outcomes.publish(probedWith(mediaFileId, SNAPSHOT));
    var mediaFileUri = FilepathCodec.encode(loop.resolve("Movie.mkv"));

    assertThatThrownBy(() -> reader.inputsOf(mediaFileId, mediaFileUri))
        .isInstanceOf(UncheckedIOException.class);
  }

  @Test
  @EnabledOnOs(
      value = OS.LINUX,
      disabledReason = "macOS file systems refuse a name that is not valid UTF-8")
  @DisplayName("Should leave out a subtitle file when its name is not valid UTF-8")
  void shouldLeaveOutASubtitleFileWhenItsNameIsNotValidUtf8() throws IOException {
    var mediaFile = write("Movie.mkv");
    var english = write("Movie.en.srt");
    Files.writeString(Path.of(URI.create(folder.toUri() + "Movie.%FF.srt")), CUE);
    outcomes.publish(probedWith(mediaFileId, SNAPSHOT));

    var inputs = reader.inputsOf(mediaFileId, FilepathCodec.encode(mediaFile));

    assertThat(inputs)
        .map(SubtitleExtractionInputs::tracks)
        .contains(List.of(subtitleFileTrack(0, english).languageTag(Optional.of("en")).build()));
  }

  @Test
  @EnabledOnOs(
      value = OS.LINUX,
      disabledReason = "macOS file systems refuse a name that is not valid UTF-8")
  @DisplayName(
      "Should list no subtitle file when the media file's name is not valid UTF-8 and a subtitle"
          + " file's name carries its replacement characters")
  void shouldListNoSubtitleFileWhenTheMediaFilesNameIsNotValidUtf8() throws IOException {
    var mediaFile = Files.writeString(Path.of(URI.create(folder.toUri() + "Movie%FF.mkv")), CUE);
    Files.writeString(Path.of(URI.create(folder.toUri() + "Movie%EF%BF%BD.en.srt")), CUE);
    outcomes.publish(probedWith(mediaFileId, SNAPSHOT));

    var inputs = reader.inputsOf(mediaFileId, FilepathCodec.encode(mediaFile));

    assertThat(inputs).map(SubtitleExtractionInputs::tracks).contains(List.of());
  }

  private Path write(String fileName) throws IOException {
    return Files.writeString(folder.resolve(fileName), CUE);
  }

  private static URI uriOf(Path file) {
    return URI.create(FilepathCodec.encode(file));
  }

  private static SourceFileSnapshot snapshotOf(Path file) throws IOException {
    return SourceFileSnapshot.of(Files.readAttributes(file, BasicFileAttributes.class));
  }

  private static Arguments subtitleFileChange(String name, SubtitleFileChange change) {
    return Arguments.of(Named.of(name, change));
  }

  /** A change to the subtitle files in the media file's folder. */
  @FunctionalInterface
  private interface SubtitleFileChange {
    void applyTo(Path folder) throws IOException;
  }

  // The fixture's video stream at index 0, whose keyframes carry caption data.
  private static StreamInfo.StreamInfoBuilder captionedVideo() {
    return SubtitleProbeFixture.VIDEO.toBuilder().captionData(Presence.PRESENT);
  }
}
