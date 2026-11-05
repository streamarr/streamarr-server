package com.streamarr.server.services.streaming.playlist;

import static com.streamarr.server.fixtures.StreamSessionFixture.defaultProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SEVEN_ONE;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SURROUND;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.directPlayableProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.upTo;
import static com.streamarr.server.support.HlsPlaylistLines.attributesOf;
import static com.streamarr.server.support.HlsPlaylistLines.streamUrlQuery;
import static com.streamarr.server.support.SessionAudioDeliveryTestSupport.renditionsOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.SessionAudioDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.VideoFormatConstraint;
import com.streamarr.server.domain.streaming.VideoPlaybackFacts;
import com.streamarr.server.fixtures.UploadBudgetFixture;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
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
  // The last number of an RFC 6381 mp4a codec string is the MPEG-4 audio object type: 2 for AAC-LC,
  // 5 for HE-AAC and 29 for HE-AAC v2.
  private static final String AAC_LC = "mp4a.40.2";
  private static final String HE_AAC = "mp4a.40.5";
  private static final String HE_AAC_V2 = "mp4a.40.29";
  // A copy carries the codec string that the probe stored for its video (ADR 0013).
  private static final String PROBED_H264 =
      directPlayableProbeBuilder()
          .build()
          .videoPlaybackFacts()
          .flatMap(VideoPlaybackFacts::codecString)
          .orElseThrow();
  private static final Duration MEDIA_END = Duration.ofSeconds(7_200);
  private static final Duration A_SEGMENT_BEFORE_THE_END =
      MEDIA_END.minus(AudioSessionRig.SEGMENT_DURATION);

  private final AudioSessionRig rig = new AudioSessionRig();
  private final HlsPlaylistService playlists =
      new HlsPlaylistService(
          StreamingProperties.builder()
              .targetSegmentDuration(AudioSessionRig.SEGMENT_DURATION)
              .sessionTimeout(Duration.ofSeconds(60))
              .build(),
          UploadBudgetFixture.OFF);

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
                + "DEFAULT=YES,AUTOSELECT=YES,CHANNELS=\"2\",URI=\"audio/1/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"French\",LANGUAGE=\"fr\","
                + "AUTOSELECT=YES,CHANNELS=\"2\",URI=\"audio/2/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"");
    assertThat(streamInfTags(playlist))
        .isNotEmpty()
        .allSatisfy(tag -> {
          assertThat(tag).contains("AUDIO=\"audio\"");
          assertThat(audioCodecsOf(tag)).containsExactly("mp4a.40.2");
        });
  }

  // RFC 8216 section 4.3.4.2: a variant's CODECS lists every format in any rendition it references.
  @Test
  @DisplayName(
      "Should list each audio rendition's codec on every encoded variant when two renditions carry"
          + " different codecs")
  void
      shouldListEachAudioRenditionsCodecOnEveryEncodedVariantWhenTwoRenditionsCarryDifferentCodecs() {
    var session =
        renditionsSession(
            sessionDeclaringAac(english("aac", STEREO).isDefault(true), aacTrack("fre", HE_AAC))
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(session.getVariants()).isNotEmpty();
    assertThat(streamInfTags(playlist))
        .hasSameSizeAs(session.getVariants())
        .allSatisfy(tag -> assertThat(audioCodecsOf(tag)).containsExactly(AAC_LC, HE_AAC));
  }

  @Test
  @DisplayName(
      "Should list the copied video's codec and then each audio rendition's codec when the"
          + " renditions of a copy carry different codecs")
  void
      shouldListTheCopiedVideosCodecAndThenEachAudioRenditionsCodecWhenTheRenditionsOfACopyCarryDifferentCodecs() {
    var session =
        renditionsSession(
            sessionDeclaringAac(english("aac", STEREO).isDefault(true), aacTrack("fre", HE_AAC))
                .probe(directPlayableProbeBuilder()));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(session.getTranscodeDecision().transcodeMode().copiesVideo()).isTrue();
    assertThat(streamInfTags(playlist))
        .first()
        .satisfies(tag -> assertThat(codecsOf(tag)).containsExactly(PROBED_H264, AAC_LC, HE_AAC));
    assertThat(streamInfTags(playlist))
        .hasSizeGreaterThan(1)
        .allSatisfy(tag -> assertThat(audioCodecsOf(tag)).containsExactly(AAC_LC, HE_AAC));
  }

  @Test
  @DisplayName(
      "Should list the default track's codec first and every other rendition's codec once in"
          + " rendition order when the default track follows another track")
  void
      shouldListTheDefaultTracksCodecFirstAndEveryOtherRenditionsCodecOnceInRenditionOrderWhenTheDefaultTrackFollowsAnotherTrack() {
    var session =
        renditionsSession(
            sessionDeclaringAac(
                    aacTrack("fre", HE_AAC),
                    english("aac", STEREO).isDefault(true),
                    aacTrack("ger", HE_AAC_V2),
                    aacTrack("spa", HE_AAC))
                .probe(directPlayableProbeBuilder()));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(renditionsOf(session).defaultTrackStreamIndex()).isEqualTo(2);
    assertThat(streamInfTags(playlist))
        .first()
        .satisfies(tag ->
            assertThat(codecsOf(tag)).containsExactly(PROBED_H264, AAC_LC, HE_AAC, HE_AAC_V2));
    assertThat(streamInfTags(playlist))
        .hasSizeGreaterThan(1)
        .allSatisfy(
            tag -> assertThat(audioCodecsOf(tag)).containsExactly(AAC_LC, HE_AAC, HE_AAC_V2));
  }

  @Test
  @DisplayName(
      "Should list only the default track's codec when the stream session multiplexes its audio"
          + " beside a track of another codec")
  void
      shouldListOnlyTheDefaultTracksCodecWhenTheStreamSessionMultiplexesItsAudioBesideATrackOfAnotherCodec() {
    rig.transcodeExecutor().setDeliversAudioRenditions(false);
    var session =
        rig.createSession(
            sessionDeclaringAac(english("aac", STEREO).isDefault(true), aacTrack("fre", HE_AAC)));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(session.getTranscodeDecision().audioDelivery())
        .isInstanceOf(SessionAudioDelivery.Multiplexed.class);
    assertThat(streamInfTags(playlist))
        .isNotEmpty()
        .allSatisfy(tag -> assertThat(audioCodecsOf(tag)).containsExactly(AAC_LC));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksWhoseCodecNoRenditionDelivers")
  @DisplayName(
      "Should list only the codecs that the renditions deliver when the file holds a dependent"
          + " track or a replacement audio track")
  void
      shouldListOnlyTheCodecsThatTheRenditionsDeliverWhenTheFileHoldsADependentTrackOrAReplacementAudioTrack(
          UndeliveredCodec file) {
    var session = renditionsSession(file.session());

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(streamInfTags(playlist))
        .isNotEmpty()
        .allSatisfy(tag ->
            assertThat(audioCodecsOf(tag)).containsExactlyElementsOf(file.deliveredAudioCodecs()));
  }

  static Stream<Arguments> tracksWhoseCodecNoRenditionDelivers() {
    return Stream.of(
        undeliveredCodec(
            "a dependent HE-AAC track",
            UndeliveredCodec.builder()
                .session(
                    sessionDeclaringAac(
                        english("aac", STEREO).isDefault(true),
                        aacTrack("fre", HE_AAC)
                            .audioProperties(
                                Optional.of(
                                    AudioStreamProperties.builder()
                                        .channelLayout(Optional.of(STEREO.name()))
                                        .dependent(true)
                                        .build()))))
                .deliveredAudioCodecs(List.of(AAC_LC))),
        undeliveredCodec(
            "an HE-AAC track that ends a segment or more after the video and the default track",
            UndeliveredCodec.builder()
                .session(
                    sessionDeclaringAac(
                            english("aac", STEREO)
                                .isDefault(true)
                                .endTime(Optional.of(A_SEGMENT_BEFORE_THE_END)),
                            aacTrack("fre", HE_AAC).endTime(Optional.of(MEDIA_END)))
                        .videoEnd(Optional.of(A_SEGMENT_BEFORE_THE_END))
                        .probe(defaultProbeBuilder().duration(MEDIA_END)))
                .deliveredAudioCodecs(List.of(AAC_LC))),
        undeliveredCodec(
            "a TrueHD track that the AC-3 session encodes and its own session would copy",
            UndeliveredCodec.builder()
                .session(
                    sessionWith(
                            english("truehd", SEVEN_ONE)
                                .isDefault(true)
                                .bitDepth(OptionalInt.of(24))
                                .endTime(Optional.of(MEDIA_END)),
                            english("ac3", SURROUND).endTime(Optional.of(MEDIA_END)))
                        .videoEnd(Optional.of(MEDIA_END))
                        .probe(defaultProbeBuilder().duration(MEDIA_END))
                        .audioTrackPosition(OptionalInt.of(1))
                        .declaration(
                            declaring(upTo(AudioCodec.TRUEHD, 8), upTo(AudioCodec.AC3, 6))))
                .deliveredAudioCodecs(List.of("ac-3"))));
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
                + "URI=\"audio/2/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"");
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
                + "URI=\"audio/1/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"");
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
                + "URI=\"audio/2/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"");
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
                + "URI=\"audio/1/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"");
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
                + "DEFAULT=YES,AUTOSELECT=YES,CHANNELS=\"2\",URI=\"audio/1/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"");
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

  @Test
  @DisplayName(
      "Should name audio renditions by language and flags when the probe omitted every title and"
          + " handler name")
  void shouldNameAudioRenditionsByLanguageAndFlagsWhenTheProbeOmittedEveryTitleAndHandlerName() {
    var session =
        renditionsSession(
            sessionDeclaringAac(
                    english("aac", STEREO),
                    english("aac", STEREO).language(Optional.of("jpn")),
                    english("aac", STEREO).comment(Optional.of(true)))
                .streamTitlesOmitted(Optional.of(true)));

    var playlist = playlists.generateMultivariantPlaylist(session, TOKEN);

    assertThat(audioTags(playlist))
        .extracting(tag -> attributesOf(tag).get("NAME"))
        .containsExactly("\"English\"", "\"Japanese\"", "\"English Commentary\"");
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
            "FFmpeg's generic GoPro metadata handler name without a title",
            List.of(english("aac", STEREO).handlerName(Optional.of("GoPro MET"))),
            List.of("English")),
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
                + "DEFAULT=YES,AUTOSELECT=YES,CHANNELS=\"2\",URI=\"audio/1/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English Commentary\","
                + "LANGUAGE=\"en\",AUTOSELECT=YES,CHANNELS=\"2\",URI=\"audio/2/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English Audio description\","
                + "LANGUAGE=\"en\",AUTOSELECT=YES,"
                + "CHARACTERISTICS=\"public.accessibility.describes-video\",CHANNELS=\"2\","
                + "URI=\"audio/3/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"",
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English Music and effects\","
                + "LANGUAGE=\"en\",AUTOSELECT=NO,CHANNELS=\"2\",URI=\"audio/4/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"");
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
                + "AUTOSELECT=YES,CHANNELS=\"2\",URI=\"audio/1/stream.m3u8?"
                + streamUrlQuery(session, TOKEN)
                + "\"");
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
        .contains(
            "#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-MAP:URI=\"init.mp4?"
                + streamUrlQuery(session, TOKEN)
                + "\"\n")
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

  private static Arguments undeliveredCodec(
      String file, UndeliveredCodec.UndeliveredCodecBuilder undelivered) {
    return Arguments.of(Named.of(file, undelivered.build()));
  }

  private static StreamInfo.StreamInfoBuilder aacTrack(String language, String codecString) {
    return english("aac", STEREO)
        .language(Optional.of(language))
        .codecString(Optional.of(codecString));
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
        .filter(line ->
            line.startsWith("#EXT-X-TARGETDURATION")
                || line.startsWith("#EXTINF")
                || line.startsWith("segment"))
        .toList();
  }

  /** The audio tracks of a file, after its video, and the names of their renditions in order. */
  @Builder
  private record NamesCase(List<StreamInfo.StreamInfoBuilder> tracks, List<String> names) {}

  /**
   * A session of a file with a track whose own codec no rendition delivers, and the audio codecs
   * that its renditions deliver, the default track's first.
   */
  @Builder
  private record UndeliveredCodec(
      AudioSessionRig.SessionRequest.SessionRequestBuilder session,
      List<String> deliveredAudioCodecs) {}
}
