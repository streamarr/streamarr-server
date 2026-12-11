package com.streamarr.server.services.streaming;

import static com.streamarr.server.services.streaming.AudioSessionRig.SEVEN_ONE;
import static com.streamarr.server.services.streaming.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.AudioSessionRig.SURROUND;
import static com.streamarr.server.services.streaming.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.AudioSessionRig.sessionWith;
import static com.streamarr.server.services.streaming.AudioSessionRig.upTo;
import static com.streamarr.server.support.HlsPlaylistLines.attributesOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.properties.StreamingProperties;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import lombok.Builder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Audio Rendition Playlist Tests")
class AudioRenditionPlaylistTest {

  private static final String TOKEN = "t";
  private static final String DOLBY_ATMOS_PROFILE = "Dolby Digital Plus + Dolby Atmos";

  private final AudioSessionRig rig = new AudioSessionRig();
  private final HlsPlaylistService playlists =
      new HlsPlaylistService(
          StreamingProperties.builder()
              .targetSegmentDuration(AudioSessionRig.SEGMENT_DURATION)
              .sessionTimeout(Duration.ofSeconds(60))
              .build());

  @BeforeEach
  void deliverAudioRenditions() {
    rig.transcodeExecutor().setDeliversAudioRenditions(true);
  }

  @Test
  @DisplayName(
      "Should list each audio track as an audio rendition of one group that every variant"
          + " references when the stream session delivers audio renditions")
  void
      shouldListEachAudioTrackAsAnAudioRenditionOfOneGroupWhenTheStreamSessionDeliversRenditions() {
    var session =
        renditionsSession(
            sessionDeclaringAac(
                english("aac", STEREO).isDefault(true),
                english("aac", STEREO).language(Optional.of("fre"))));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist))
        .containsExactly(
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",LANGUAGE=\"en\","
                + "DEFAULT=YES,AUTOSELECT=YES,CHANNELS=\"2\",URI=\"audio/1/stream.m3u8?t=t\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"French\",LANGUAGE=\"fr\","
                + "AUTOSELECT=YES,CHANNELS=\"2\",URI=\"audio/2/stream.m3u8?t=t\"");
    assertThat(streamInfTags(playlist))
        .isNotEmpty()
        .allSatisfy(
            tag -> {
              assertThat(tag).contains("AUDIO=\"audio\"");
              assertThat(audioCodecsOf(tag)).containsExactly("mp4a.40.2");
            });
  }

  @Test
  @DisplayName(
      "Should list a music-and-effects rendition without automatic selection when another track"
          + " plays as the default track")
  void shouldListAMusicAndEffectsRenditionWithoutAutomaticSelectionWhenAnotherTrackIsTheDefault() {
    var session =
        renditionsSession(
            sessionDeclaringAac(
                english("aac", STEREO).isDefault(true), musicAndEffects(english("aac", STEREO))));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist))
        .last()
        .isEqualTo(
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English Music and effects\","
                + "LANGUAGE=\"en\",AUTOSELECT=NO,CHANNELS=\"2\","
                + "URI=\"audio/2/stream.m3u8?t=t\"");
  }

  static Stream<Arguments> wordsThatMarkMusicAndEffects() {
    return Stream.of(
        Arguments.of(Named.of("a title", writtenName("Music and effects"))),
        Arguments.of(Named.of("an abbreviated title", writtenName("M&E"))),
        Arguments.of(Named.of("an ampersand title", writtenName("Music & effects"))),
        Arguments.of(
            Named.<UnaryOperator<StreamInfo.StreamInfoBuilder>>of(
                "a handler name without a title",
                track -> track.handlerName(Optional.of("Music and effects")))));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("wordsThatMarkMusicAndEffects")
  @DisplayName(
      "Should list a music-and-effects rendition without automatic selection when its written name"
          + " marks it and another track plays as the default track")
  void
      shouldListAMusicAndEffectsRenditionWithoutAutomaticSelectionWhenItsWrittenNameMarksItAndAnotherTrackIsTheDefault(
          UnaryOperator<StreamInfo.StreamInfoBuilder> mark) {
    var session =
        renditionsSession(
            sessionDeclaringAac(
                english("aac", STEREO).isDefault(true), mark.apply(english("aac", STEREO))));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist)).last().asString().contains(",AUTOSELECT=NO,");
  }

  @Test
  @DisplayName(
      "Should select a rendition automatically when a commentary disposition outranks the"
          + " music-and-effects word in its title")
  void
      shouldSelectARenditionAutomaticallyWhenACommentaryDispositionOutranksTheMusicAndEffectsWordInItsTitle() {
    var session =
        renditionsSession(
            sessionDeclaringAac(
                english("aac", STEREO).isDefault(true),
                english("aac", STEREO)
                    .title(Optional.of("Music and effects"))
                    .comment(Optional.of(true))));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist)).last().asString().contains(",AUTOSELECT=YES,");
  }

  @Test
  @DisplayName(
      "Should select a music-and-effects rendition automatically when it plays as the default"
          + " track")
  void shouldSelectAMusicAndEffectsRenditionAutomaticallyWhenItPlaysAsTheDefaultTrack() {
    var session = renditionsSession(sessionDeclaringAac(musicAndEffects(english("aac", STEREO))));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist))
        .containsExactly(
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English Music and effects\","
                + "LANGUAGE=\"en\",DEFAULT=YES,AUTOSELECT=YES,CHANNELS=\"2\","
                + "URI=\"audio/1/stream.m3u8?t=t\"");
  }

  @Test
  @DisplayName(
      "Should mark an audio description rendition as describing the video when its track carries"
          + " the visual-impaired disposition")
  void
      shouldMarkAnAudioDescriptionRenditionAsDescribingTheVideoWhenItsTrackIsForVisualImpairment() {
    var session =
        renditionsSession(
            sessionDeclaringAac(
                english("aac", STEREO).isDefault(true),
                english("aac", STEREO)
                    .audioProperties(
                        Optional.of(
                            AudioStreamProperties.builder()
                                .channelLayout(Optional.of(STEREO.name()))
                                .visualImpaired(true)
                                .build()))));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist))
        .last()
        .isEqualTo(
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English Audio description\","
                + "LANGUAGE=\"en\",AUTOSELECT=YES,"
                + "CHARACTERISTICS=\"public.accessibility.describes-video\",CHANNELS=\"2\","
                + "URI=\"audio/2/stream.m3u8?t=t\"");
  }

  @Test
  @DisplayName(
      "Should advertise 16/JOC channels and the E-AC-3 codec when the stream session copies an"
          + " E-AC-3 track with Dolby Atmos")
  void shouldAdvertiseJocChannelsAndTheEac3CodecWhenTheSessionCopiesAnEac3TrackWithDolbyAtmos() {
    var session =
        renditionsSession(
            sessionDeclaringAac(
                    english("eac3", SURROUND)
                        .isDefault(true)
                        .audioProfile(Optional.of(DOLBY_ATMOS_PROFILE)))
                .declaration(declaring(upTo(AudioCodec.EAC3, 6))));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist))
        .containsExactly(
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",LANGUAGE=\"en\","
                + "DEFAULT=YES,AUTOSELECT=YES,CHANNELS=\"16/JOC\","
                + "URI=\"audio/1/stream.m3u8?t=t\"");
    assertThat(streamInfTags(playlist))
        .isNotEmpty()
        .allSatisfy(tag -> assertThat(audioCodecsOf(tag)).containsExactly("ec-3"));
  }

  @Test
  @DisplayName(
      "Should advertise the encode's channel count when the stream session encodes an E-AC-3"
          + " track with Dolby Atmos")
  void shouldAdvertiseTheEncodesChannelCountWhenTheSessionEncodesAnEac3TrackWithDolbyAtmos() {
    var session =
        renditionsSession(
            sessionDeclaringAac(
                english("eac3", SURROUND)
                    .isDefault(true)
                    .audioProfile(Optional.of(DOLBY_ATMOS_PROFILE))));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist))
        .containsExactly(
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",LANGUAGE=\"en\","
                + "DEFAULT=YES,AUTOSELECT=YES,CHANNELS=\"2\",URI=\"audio/1/stream.m3u8?t=t\"");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksAndTheirNames")
  @DisplayName(
      "Should name each audio rendition from its track's written name, language, flags, format and"
          + " layout when a session lists the file's audio tracks")
  void
      shouldNameEachAudioRenditionFromItsTracksWrittenNameLanguageFlagsFormatAndLayoutWhenASessionListsTheFilesAudioTracks(
          NamesCase file) {
    var session = renditionsSession(sessionDeclaringAac(file.tracks()));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist))
        .extracting(tag -> attributesOf(tag).get("NAME"))
        .containsExactlyElementsOf(file.names().stream().map(name -> '"' + name + '"').toList());
  }

  static Stream<Arguments> tracksAndTheirNames() {
    return Stream.of(
        namesCase(
            "a unique title",
            List.of(
                english("aac", STEREO), english("aac", STEREO).title(Optional.of("Stereo mix"))),
            List.of("English", "Stereo mix")),
        namesCase(
            "a title that another track shares",
            List.of(
                english("aac", STEREO).title(Optional.of("Main")),
                english("aac", STEREO).language(Optional.of("fre")).title(Optional.of("Main"))),
            List.of("English", "French")),
        namesCase(
            "a handler name without a title",
            List.of(
                english("aac", STEREO),
                english("aac", STEREO).handlerName(Optional.of("Stereo mix"))),
            List.of("English", "Stereo mix")),
        namesCase(
            "a generic handler name without a title",
            List.of(
                english("aac", STEREO),
                english("aac", STEREO)
                    .language(Optional.of("fre"))
                    .handlerName(Optional.of("SoundHandler"))),
            List.of("English", "French")),
        namesCase(
            "untitled tracks in TrueHD 7.1 and AC-3 5.1",
            List.of(english("truehd", SEVEN_ONE), english("ac3", SURROUND)),
            List.of("English · TrueHD 7.1", "English · AC-3 5.1")),
        namesCase(
            "two untitled AC-3 5.1 tracks",
            List.of(english("ac3", SURROUND), english("ac3", SURROUND)),
            List.of("English · AC-3 5.1", "English · AC-3 5.1 2")),
        namesCase(
            "a DTS-HD MA track",
            List.of(
                english("dts", SURROUND).audioProfile(Optional.of("DTS-HD MA")),
                english("ac3", SURROUND)),
            List.of("English · DTS-HD MA 5.1", "English · AC-3 5.1")),
        namesCase(
            "a track without a known layout",
            List.of(
                english("ac3", SURROUND)
                    .audioProperties(Optional.of(AudioStreamProperties.builder().build())),
                english("ac3", SURROUND)),
            List.of("English · AC-3 6 channels", "English · AC-3 5.1")),
        namesCase(
            "a track with the comment disposition",
            List.of(english("aac", STEREO), english("aac", STEREO).comment(Optional.of(true))),
            List.of("English", "English Commentary")));
  }

  @Test
  @DisplayName(
      "Should mark only the audio description rendition as describing the video when its track"
          + " carries only the descriptions disposition")
  void
      shouldMarkOnlyTheAudioDescriptionRenditionAsDescribingTheVideoWhenItsTrackCarriesOnlyTheDescriptionsDisposition() {
    var session =
        renditionsSession(
            sessionDeclaringAac(
                english("aac", STEREO).isDefault(true),
                english("aac", STEREO).comment(Optional.of(true)),
                english("aac", STEREO)
                    .audioProperties(
                        Optional.of(
                            AudioStreamProperties.builder()
                                .channelLayout(Optional.of(STEREO.name()))
                                .descriptions(true)
                                .build())),
                musicAndEffects(english("aac", STEREO))));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist))
        .containsExactly(
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",LANGUAGE=\"en\","
                + "DEFAULT=YES,AUTOSELECT=YES,CHANNELS=\"2\",URI=\"audio/1/stream.m3u8?t=t\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English Commentary\","
                + "LANGUAGE=\"en\",AUTOSELECT=YES,CHANNELS=\"2\",URI=\"audio/2/stream.m3u8?t=t\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English Audio description\","
                + "LANGUAGE=\"en\",AUTOSELECT=YES,"
                + "CHARACTERISTICS=\"public.accessibility.describes-video\",CHANNELS=\"2\","
                + "URI=\"audio/3/stream.m3u8?t=t\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English Music and effects\","
                + "LANGUAGE=\"en\",AUTOSELECT=NO,CHANNELS=\"2\",URI=\"audio/4/stream.m3u8?t=t\"");
  }

  @Test
  @DisplayName(
      "Should name a copied E-AC-3 track with Dolby Atmos by its format, Atmos and layout when its"
          + " name collides with another track's")
  void
      shouldNameACopiedEac3TrackWithDolbyAtmosByItsFormatAtmosAndLayoutWhenItsNameCollidesWithAnotherTracks() {
    var session =
        renditionsSession(
            sessionDeclaringAac(atmosSevenOne(), english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.EAC3, 8))));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist).getFirst()).contains(",CHANNELS=\"16/JOC\",");
    assertThat(audioTags(playlist))
        .extracting(tag -> attributesOf(tag).get("NAME"))
        .containsExactly("\"English · E-AC-3 Atmos 7.1\"", "\"English · AC-3 5.1\"");
  }

  @Test
  @DisplayName(
      "Should leave Atmos out of an encoded E-AC-3 track's name when its name collides with another"
          + " track's")
  void shouldLeaveAtmosOutOfAnEncodedEac3TracksNameWhenItsNameCollidesWithAnotherTracks() {
    var session = renditionsSession(sessionDeclaringAac(atmosSevenOne(), english("ac3", SURROUND)));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist).getFirst()).doesNotContain("16/JOC");
    assertThat(audioTags(playlist))
        .extracting(tag -> attributesOf(tag).get("NAME"))
        .containsExactly("\"English · E-AC-3 7.1\"", "\"English · AC-3 5.1\"");
  }

  @Test
  @DisplayName(
      "Should name the rendition Unknown and give no language when its track names no language")
  void shouldNameTheRenditionUnknownAndGiveNoLanguageWhenItsTrackNamesNoLanguage() {
    var session =
        renditionsSession(
            sessionDeclaringAac(english("aac", STEREO).isDefault(true).language(Optional.empty())));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist))
        .containsExactly(
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"Unknown\",DEFAULT=YES,"
                + "AUTOSELECT=YES,CHANNELS=\"2\",URI=\"audio/1/stream.m3u8?t=t\"");
  }

  @Test
  @DisplayName(
      "Should list the video's media segments behind the rendition's initialization segment when it"
          + " generates an audio rendition's media playlist")
  void
      shouldListTheVideosMediaSegmentsBehindTheRenditionsInitializationSegmentWhenItGeneratesAnAudioRenditionsMediaPlaylist() {
    var session =
        renditionsSession(
            sessionDeclaringAac(
                    english("aac", STEREO).isDefault(true),
                    english("aac", STEREO).language(Optional.of("fre")))
                .videoEnd(Optional.of(Duration.ofSeconds(20))));

    var rendition = playlists.generateAudioRenditionPlaylist(session, TOKEN);

    var video = playlists.generateMediaPlaylist(session, firstVariantLabel(session), TOKEN);
    assertThat(rendition)
        .startsWith("#EXTM3U\n#EXT-X-VERSION:6\n")
        .contains("#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-MAP:URI=\"init.mp4?t=t\"\n")
        .endsWith("#EXT-X-ENDLIST\n");
    assertThat(segmentLines(rendition)).isNotEmpty().isEqualTo(segmentLines(video));
  }

  private StreamSession renditionsSession(
      AudioSessionRig.SessionRequest.SessionRequestBuilder request) {
    var session = rig.createSession(request);
    assertThat(session.getTranscodeDecision().audioDelivery())
        .isInstanceOf(SessionAudioDelivery.Renditions.class);
    return session;
  }

  private static AudioSessionRig.SessionRequest.SessionRequestBuilder sessionDeclaringAac(
      StreamInfo.StreamInfoBuilder... tracks) {
    return sessionDeclaringAac(List.of(tracks));
  }

  private static AudioSessionRig.SessionRequest.SessionRequestBuilder sessionDeclaringAac(
      List<StreamInfo.StreamInfoBuilder> tracks) {
    return sessionWith(tracks).declaration(declaring());
  }

  private static Arguments namesCase(
      String file, List<StreamInfo.StreamInfoBuilder> tracks, List<String> names) {
    return Arguments.of(Named.of(file, NamesCase.builder().tracks(tracks).names(names).build()));
  }

  private static StreamInfo.StreamInfoBuilder atmosSevenOne() {
    return english("eac3", SEVEN_ONE)
        .isDefault(true)
        .audioProfile(Optional.of(DOLBY_ATMOS_PROFILE));
  }

  private static UnaryOperator<StreamInfo.StreamInfoBuilder> writtenName(String title) {
    return track -> track.title(Optional.of(title));
  }

  private static StreamInfo.StreamInfoBuilder musicAndEffects(StreamInfo.StreamInfoBuilder track) {
    return track.audioProperties(
        Optional.of(
            AudioStreamProperties.builder()
                .channelLayout(Optional.of(STEREO.name()))
                .cleanEffects(true)
                .build()));
  }

  private static String firstVariantLabel(StreamSession session) {
    if (session.getVariants().isEmpty()) {
      return StreamSession.defaultVariant();
    }

    return session.getVariants().getFirst().label();
  }

  private static List<String> audioTags(String playlist) {
    return playlist.lines().filter(line -> line.startsWith("#EXT-X-MEDIA:TYPE=AUDIO")).toList();
  }

  private static List<String> streamInfTags(String playlist) {
    return playlist.lines().filter(line -> line.startsWith("#EXT-X-STREAM-INF:")).toList();
  }

  private static List<String> codecsOf(String streamInfTag) {
    var codecs = attributesOf(streamInfTag).get("CODECS");
    return List.of(codecs.substring(1, codecs.length() - 1).split(","));
  }

  // The video's codec string leads every variant's CODECS.
  private static List<String> audioCodecsOf(String streamInfTag) {
    var codecs = codecsOf(streamInfTag);
    return codecs.subList(1, codecs.size());
  }

  private static List<String> segmentLines(String mediaPlaylist) {
    return mediaPlaylist
        .lines()
        .filter(
            line ->
                line.startsWith("#EXT-X-TARGETDURATION")
                    || line.startsWith("#EXTINF")
                    || line.startsWith("segment"))
        .toList();
  }

  /** The audio tracks of a file, after its video, and the names of their renditions in order. */
  @Builder
  private record NamesCase(List<StreamInfo.StreamInfoBuilder> tracks, List<String> names) {}
}
