package com.streamarr.server.services.streaming.streamsession;

import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.aacEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.audioEntryBuilder;
import static com.streamarr.server.fixtures.ClientCapabilityDeclarationFixture.h264EntryBuilder;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SEVEN_ONE;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.STEREO;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.SURROUND;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.declaring;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.directPlayableProbeBuilder;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.english;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.sessionWith;
import static com.streamarr.server.services.streaming.streamsession.AudioSessionRig.upTo;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.language.Language;
import com.streamarr.server.domain.streaming.AudioCapabilityEntry;
import com.streamarr.server.domain.streaming.AudioCodec;
import com.streamarr.server.domain.streaming.AudioDecision;
import com.streamarr.server.domain.streaming.AudioMode;
import com.streamarr.server.domain.streaming.AudioStreamProperties;
import com.streamarr.server.domain.streaming.ClientCapabilityDeclaration;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamInfo;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamingOptions;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.services.streaming.decision.VideoFormatConstraint;
import com.streamarr.server.services.streaming.streamsession.AudioSessionRig.TrackLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.function.Supplier;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Default Track Ranking Tests")
class DefaultTrackRankingTest {

  private static final String TRUEHD_ATMOS = "Dolby TrueHD + Dolby Atmos";
  private static final String EAC3_ATMOS = "Dolby Digital Plus + Dolby Atmos";

  private final AudioSessionRig rig = new AudioSessionRig();

  // #503: the TrueHD track's best delivery is an E-AC-3 5.1 encode, which the AC-3 copy matches in
  // channels, and the flagged stereo AAC copy keeps fewer channels than that encode.
  @ParameterizedTest(name = "{0}")
  @MethodSource("ordersOfAacTrueHdAndAc3")
  @DisplayName(
      "Should copy the AC-3 5.1 track as the default track in every stream order when a flagged"
          + " AAC stereo track and a TrueHD track that only an E-AC-3 5.1 encode reaches share its"
          + " language")
  void shouldCopyTheAc3TrackInEveryStreamOrderWhenAFlaggedAacTrackAndATrueHdTrackShareItsLanguage(
      List<OrderedTrack> order) {
    var session =
        rig.createSession(
            sessionWith(order.stream().map(OrderedTrack::track).toList())
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.EAC3, 6))));

    assertDefaultTrack(
        session, order.indexOf(OrderedTrack.AC3_SURROUND) + 1, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName(
      "Should copy the AC-3 5.1 track as the default track when the TrueHD 5.1 default track would"
          + " be encoded to AC-3 5.1")
  void shouldCopyTheAc3TrackAsTheDefaultTrackWhenTheTrueHdDefaultTrackWouldBeEncodedToAc3() {
    var session =
        rig.createSession(
            sessionWith(trueHd(SURROUND).isDefault(true), english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName(
      "Should encode the TrueHD 5.1 default track to AC-3 5.1 when the other AC-3 track is stereo")
  void shouldEncodeTheTrueHdDefaultTrackToAc3WhenTheOtherAc3TrackIsStereo() {
    var session =
        rig.createSession(
            sessionWith(trueHd(SURROUND).isDefault(true), english("ac3", STEREO))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 1, Delivery.encoded("ac3", 6));
  }

  @Test
  @DisplayName(
      "Should encode the TrueHD 5.1 default track to FLAC when a FLAC entry accepts 6 channels"
          + " beside a copyable AC-3 5.1 track")
  void shouldEncodeTheTrueHdDefaultTrackToFlacWhenAFlacEntryAccepts6Channels() {
    var session =
        rig.createSession(
            sessionWith(trueHd(SURROUND).isDefault(true), english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.FLAC, 6))));

    assertDefaultTrack(session, 1, Delivery.encoded("flac", 6));
  }

  // #503: a FLAC downmix of a lossless track ranks as a FLAC encode of a lossless track, so only
  // without FLAC does the AC-3 copy match the TrueHD track's E-AC-3 5.1 encode and win.
  @ParameterizedTest(name = "{0}")
  @MethodSource("flacMaximumsBesideATrueHd71Track")
  @DisplayName(
      "Should rank a FLAC encode of the TrueHD 7.1 default track above a copy of an AC-3 5.1 track"
          + " when a FLAC entry accepts the TrueHD track")
  void shouldRankAFlacEncodeOfTheTrueHdDefaultTrackAboveAnAc3CopyWhenAFlacEntryAcceptsIt(
      FlacMaximumCase flacCase) {
    var entries = new ArrayList<>(List.of(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.EAC3, 6)));
    flacCase.flacMaximum().ifPresent(maximum -> entries.add(upTo(AudioCodec.FLAC, maximum)));

    var session =
        rig.createSession(
            sessionWith(trueHd(SEVEN_ONE).isDefault(true), english("ac3", SURROUND))
                .declaration(declaring(entries.toArray(AudioCapabilityEntry[]::new))));

    assertDefaultTrack(session, flacCase.streamIndex(), flacCase.delivery());
  }

  @Test
  @DisplayName(
      "Should copy a FLAC 5.1 track as the default track when the TrueHD 7.1 default track would be"
          + " encoded to FLAC 7.1")
  void shouldCopyAFlacTrackAsTheDefaultTrackWhenTheTrueHdDefaultTrackWouldBeEncodedToFlac() {
    var session =
        rig.createSession(
            sessionWith(trueHd(SEVEN_ONE).isDefault(true), english("flac", SURROUND))
                .declaration(declaring(upTo(AudioCodec.FLAC, 8))));

    assertDefaultTrack(session, 2, Delivery.copied("flac", 6));
  }

  // The probe reports the same codec and depth for lossless and hybrid WavPack.
  @Test
  @DisplayName(
      "Should copy AAC when the WavPack default track would be encoded to FLAC with the same channel count")
  void shouldCopyAacWhenTheWavPackDefaultTrackWouldBeEncodedToFlacWithTheSameChannelCount() {
    var session =
        rig.createSession(
            sessionWith(
                    english("wavpack", STEREO).isDefault(true).bitDepth(OptionalInt.of(24)),
                    english("aac", STEREO))
                .declaration(declaring(upTo(AudioCodec.FLAC, 2))));

    assertDefaultTrack(session, 2, Delivery.copied("aac", 2));
  }

  // A FLAC encode of DTS core adds no lossy generation, but it is not a FLAC encode of a lossless
  // track, so it ranks as a lossy encode.
  @Test
  @DisplayName(
      "Should copy the AC-3 5.1 track as the default track when the DTS core 5.1 default track"
          + " would be encoded to FLAC")
  void shouldCopyTheAc3TrackAsTheDefaultTrackWhenTheDtsCoreDefaultTrackWouldBeEncodedToFlac() {
    var session =
        rig.createSession(
            sessionWith(dts(SURROUND, "DTS").isDefault(true), english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.FLAC, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName(
      "Should encode the DTS-HD MA 5.1 default track to FLAC when a copyable AC-3 5.1 track shares"
          + " its language")
  void shouldEncodeTheDtsHdMaDefaultTrackToFlacWhenACopyableAc3TrackSharesItsLanguage() {
    var session =
        rig.createSession(
            sessionWith(dts(SURROUND, "DTS-HD MA").isDefault(true), english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.FLAC, 6))));

    assertDefaultTrack(session, 1, Delivery.encoded("flac", 6));
  }

  @Test
  @DisplayName(
      "Should encode the DTS core 5.1 default track to FLAC when the only other track is an AAC"
          + " stereo copy")
  void shouldEncodeTheDtsCoreDefaultTrackToFlacWhenTheOnlyOtherTrackIsAnAacStereoCopy() {
    var session =
        rig.createSession(
            sessionWith(dts(SURROUND, "DTS").isDefault(true), english("aac", STEREO))
                .declaration(declaring(upTo(AudioCodec.FLAC, 6))));

    assertDefaultTrack(session, 1, Delivery.encoded("flac", 6));
  }

  @Test
  @DisplayName(
      "Should copy the E-AC-3 track with Atmos as the default track when the best candidate is a"
          + " FLAC encode of TrueHD with Atmos")
  void shouldCopyTheEac3TrackWithAtmosWhenTheBestCandidateIsAFlacEncodeOfTrueHdWithAtmos() {
    var session =
        rig.createSession(
            sessionWith(
                    trueHd(SEVEN_ONE).audioProfile(Optional.of(TRUEHD_ATMOS)).isDefault(true),
                    english("eac3", SURROUND).audioProfile(Optional.of(EAC3_ATMOS)))
                .declaration(declaring(upTo(AudioCodec.EAC3, 6), upTo(AudioCodec.FLAC, 8))));

    assertDefaultTrack(session, 2, Delivery.copied("eac3", 6));
  }

  @Test
  @DisplayName(
      "Should copy the E-AC-3 track with Atmos when the TrueHD track with Atmos has only a lossy"
          + " encode")
  void shouldCopyTheEac3TrackWithAtmosWhenTheTrueHdTrackWithAtmosHasOnlyALossyEncode() {
    var session =
        rig.createSession(
            sessionWith(
                    trueHd(SEVEN_ONE).audioProfile(Optional.of(TRUEHD_ATMOS)).isDefault(true),
                    english("eac3", SURROUND).audioProfile(Optional.of(EAC3_ATMOS)))
                .declaration(declaring(upTo(AudioCodec.EAC3, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("eac3", 6));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksOutsideTheAtmosException")
  @DisplayName(
      "Should encode the TrueHD 7.1 default track to FLAC 7.1 when no E-AC-3 copy with Atmos in its"
          + " language outranks it")
  void shouldEncodeTheTrueHdDefaultTrackToFlacWhenNoEac3CopyWithAtmosInItsLanguageOutranksIt(
      AtmosCase atmosCase) {
    var session =
        rig.createSession(
            sessionWith(atmosCase.trueHd().get().isDefault(true), atmosCase.eac3().get())
                .declaration(atmosCase.declaration()));

    assertDefaultTrack(session, 1, Delivery.encoded("flac", 8));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("ordersOfAacTrueHdAndAc3")
  @DisplayName(
      "Should copy the TrueHD 7.1 track as the default track in every stream order when the client"
          + " declares TrueHD beside a flagged AAC stereo track and an AC-3 5.1 track")
  void shouldCopyTheTrueHdTrackInEveryStreamOrderWhenTheClientDeclaresTrueHd(
      List<OrderedTrack> order) {
    var session =
        rig.createSession(
            sessionWith(order.stream().map(OrderedTrack::track).toList())
                .declaration(
                    declaring(
                        upTo(AudioCodec.AC3, 6),
                        upTo(AudioCodec.EAC3, 6),
                        upTo(AudioCodec.TRUEHD, 8))));

    assertDefaultTrack(
        session, order.indexOf(OrderedTrack.TRUEHD_SEVEN_ONE) + 1, Delivery.copied("truehd", 8));
  }

  @Test
  @DisplayName(
      "Should copy the TrueHD 5.1 default track when the client declares TrueHD beside a copyable"
          + " AC-3 5.1 track")
  void shouldCopyTheTrueHdDefaultTrackWhenTheClientDeclaresTrueHdBesideACopyableAc3Track() {
    var session =
        rig.createSession(
            sessionWith(trueHd(SURROUND).isDefault(true), english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.TRUEHD, 6))));

    assertDefaultTrack(session, 1, Delivery.copied("truehd", 6));
  }

  // ADR 0043: the Atmos exception lets an E-AC-3 copy with Atmos outrank only a FLAC encode of
  // TrueHD with Atmos, never a TrueHD copy, which keeps the objects too.
  @Test
  @DisplayName(
      "Should copy the TrueHD track with Atmos as the default track when the client declares TrueHD"
          + " beside an E-AC-3 track with Atmos")
  void shouldCopyTheTrueHdTrackWithAtmosWhenTheClientDeclaresTrueHdBesideAnEac3TrackWithAtmos() {
    var session =
        rig.createSession(
            sessionWith(
                    trueHd(SEVEN_ONE).audioProfile(Optional.of(TRUEHD_ATMOS)).isDefault(true),
                    english("eac3", SURROUND).audioProfile(Optional.of(EAC3_ATMOS)))
                .declaration(
                    declaring(
                        upTo(AudioCodec.EAC3, 6),
                        upTo(AudioCodec.FLAC, 8),
                        upTo(AudioCodec.TRUEHD, 8))));

    assertDefaultTrack(session, 1, Delivery.copied("truehd", 8));
  }

  @Test
  @DisplayName(
      "Should copy the DTS-HD MA track as the default track when the client declares DTS beside a"
          + " flagged AC-3 5.1 copy")
  void shouldCopyTheDtsHdMaTrackWhenTheClientDeclaresDtsBesideAFlaggedAc3Copy() {
    var session =
        rig.createSession(
            sessionWith(english("ac3", SURROUND).isDefault(true), dts(SURROUND, "DTS-HD MA"))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.DTS, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("dts", 6));
  }

  // A DTS core copy is a lossy copy, which ties with the AC-3 copy, so the file's default wins.
  @Test
  @DisplayName(
      "Should keep the flagged AC-3 5.1 copy as the default track when the client declares DTS"
          + " beside a DTS core 5.1 track")
  void shouldKeepTheFlaggedAc3CopyWhenTheClientDeclaresDtsBesideADtsCoreTrack() {
    var session =
        rig.createSession(
            sessionWith(english("ac3", SURROUND).isDefault(true), dts(SURROUND, "DTS"))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.DTS, 6))));

    assertDefaultTrack(session, 1, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName(
      "Should keep the flagged default track when another track of the same delivery has more"
          + " channels")
  void shouldKeepTheFlaggedDefaultTrackWhenAnotherTrackOfTheSameDeliveryHasMoreChannels() {
    var session =
        rig.createSession(
            sessionWith(english("ac3", SURROUND), english("ac3", STEREO).isDefault(true))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 2));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("ordersOfTwoFlacCopiesBesideAFlaggedAacTrack")
  @DisplayName(
      "Should copy the FLAC track with more channels when two FLAC copies tie above the flagged"
          + " default track")
  void shouldCopyTheFlacTrackWithMoreChannelsWhenTwoFlacCopiesTieAboveTheFlaggedDefaultTrack(
      List<OrderedTrack> order) {
    var session =
        rig.createSession(
            sessionWith(order.stream().map(OrderedTrack::track).toList())
                .declaration(declaring(upTo(AudioCodec.FLAC, 8))));

    assertDefaultTrack(
        session, order.indexOf(OrderedTrack.FLAC_SURROUND) + 1, Delivery.copied("flac", 6));
  }

  @Test
  @DisplayName(
      "Should copy the first FLAC track in stream order when two FLAC copies with the same channels"
          + " tie above the flagged default track")
  void shouldCopyTheFirstFlacTrackInStreamOrderWhenTwoFlacCopiesWithTheSameChannelsTie() {
    var session =
        rig.createSession(
            sessionWith(
                    english("aac", STEREO).isDefault(true),
                    english("flac", SURROUND),
                    english("flac", SURROUND))
                .declaration(declaring(upTo(AudioCodec.FLAC, 8))));

    assertDefaultTrack(session, 2, Delivery.copied("flac", 6));
  }

  @Test
  @DisplayName(
      "Should keep the file's flagged default track on a tie when the requested language's first"
          + " track comes before it")
  void
      shouldKeepTheFilesFlaggedDefaultTrackOnATieWhenTheRequestedLanguagesFirstTrackComesBeforeIt() {
    var session =
        rig.createSession(
            sessionWith(english("ac3", STEREO), english("ac3", SURROUND).isDefault(true))
                .declaration(declaring(upTo(AudioCodec.AC3, 6)))
                .options(requesting(Language.EN)));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName(
      "Should copy the track with more channels on a tie when the requested language holds no file"
          + " default track")
  void shouldCopyTheTrackWithMoreChannelsOnATieWhenTheRequestedLanguageHoldsNoFileDefaultTrack() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true),
                    english("ac3", STEREO).language(Optional.of("fre")),
                    english("ac3", SURROUND).language(Optional.of("fre")))
                .declaration(declaring(upTo(AudioCodec.AC3, 6)))
                .options(requesting(Language.FR)));

    assertDefaultTrack(session, 3, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName(
      "Should rank only the tracks in the requested language when a track in another language"
          + " would deliver better")
  void
      shouldRankOnlyTheTracksInTheRequestedLanguageWhenATrackInAnotherLanguageWouldDeliverBetter() {
    var session =
        rig.createSession(
            sessionWith(
                    english("flac", SURROUND).isDefault(true),
                    english("aac", STEREO).language(Optional.of("fre")),
                    trueHd(SURROUND).language(Optional.of("fre")))
                .declaration(declaring(upTo(AudioCodec.FLAC, 8)))
                .options(requesting(Language.FR)));

    assertDefaultTrack(session, 3, Delivery.encoded("flac", 6));
  }

  @Test
  @DisplayName(
      "Should rank only the default track's language when no language is requested and a track in"
          + " another language would deliver better")
  void shouldRankOnlyTheDefaultTracksLanguageWhenNoLanguageIsRequested() {
    var session =
        rig.createSession(
            sessionWith(
                    english("aac", STEREO).isDefault(true),
                    english("flac", SURROUND).language(Optional.of("jpn")))
                .declaration(declaring(upTo(AudioCodec.FLAC, 8))));

    assertDefaultTrack(session, 1, Delivery.copied("aac", 2));
  }

  // Video at 4 Mb/s plus the FLAC copy's 1.5 Mb/s passes a 4.5 Mb/s maximum, so the FLAC track
  // would step down to AAC stereo, while video plus the AC-3 copy's 448 kb/s fits (ADR 0050).
  @Test
  @DisplayName(
      "Should copy the flagged AC-3 track when the viewer's maximum bitrate would step a FLAC copy"
          + " down to AAC stereo")
  void shouldCopyTheFlaggedAc3TrackWhenTheViewersMaximumBitrateWouldStepAFlacCopyDownToAacStereo() {
    var session = rig.createSession(ac3AndFlacUnderAMaximumBitrateOf(4_500_000));

    assertDefaultTrack(session, 1, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName(
      "Should copy the FLAC track when the viewer's maximum bitrate leaves room for the FLAC copy")
  void shouldCopyTheFlacTrackWhenTheViewersMaximumBitrateLeavesRoomForTheFlacCopy() {
    var session = rig.createSession(ac3AndFlacUnderAMaximumBitrateOf(6_000_000));

    assertDefaultTrack(session, 2, Delivery.copied("flac", 2));
  }

  // An encoded video meets the maximum bitrate by lowering its picture before its audio (ADR 0050).
  @Test
  @DisplayName(
      "Should copy the FLAC track when the video is encoded under the viewer's maximum bitrate")
  void shouldCopyTheFlacTrackWhenTheVideoIsEncodedUnderTheViewersMaximumBitrate() {
    var session =
        rig.createSession(
            ac3AndFlacUnderAMaximumBitrateOf(4_500_000)
                .videoFormatConstraint(VideoFormatConstraint.ENCODE_ONLY));

    assertDefaultTrack(session, 2, Delivery.copied("flac", 2));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tagsOfTwoLanguages")
  @DisplayName(
      "Should keep the flagged default track when the other track's tag names another language")
  void shouldKeepTheFlaggedDefaultTrackWhenTheOtherTracksTagNamesAnotherLanguage(
      LanguageTags tags) {
    var session = rig.createSession(tracksTagged(tags));

    assertDefaultTrack(session, 1, Delivery.copied("aac", 2));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tagsOfOneLanguage")
  @DisplayName("Should copy the FLAC track when both tracks' tags name one language")
  void shouldCopyTheFlacTrackWhenBothTracksTagsNameOneLanguage(LanguageTags tags) {
    var session = rig.createSession(tracksTagged(tags));

    assertDefaultTrack(session, 2, Delivery.copied("flac", 6));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("tracksThatAreNeverCandidates")
  @DisplayName(
      "Should keep the flagged default track when a marked track in its language would deliver"
          + " better")
  void shouldKeepTheFlaggedDefaultTrackWhenAMarkedTrackInItsLanguageWouldDeliverBetter(
      MarkedTrack marked) {
    var session =
        rig.createSession(
            sessionWith(english("aac", STEREO).isDefault(true), marked.track().get())
                .declaration(declaring(upTo(AudioCodec.FLAC, 8))));

    assertDefaultTrack(session, 1, Delivery.copied("aac", 2));
  }

  @Test
  @DisplayName(
      "Should play the track that the viewer chose when another track in its language ranks above"
          + " it")
  void shouldPlayTheTrackThatTheViewerChoseWhenAnotherTrackInItsLanguageRanksAboveIt() {
    var session =
        rig.createSession(
            sessionWith(english("ac3", SURROUND).isDefault(true), trueHd(SEVEN_ONE))
                .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.EAC3, 6)))
                .audioTrackPosition(OptionalInt.of(1)));

    assertDefaultTrack(session, 2, Delivery.encoded("eac3", 6));
  }

  @Test
  @DisplayName(
      "Should encode the AC-3 track as the default track when the flagged default track's codec is"
          + " unknown")
  void shouldEncodeTheAc3TrackAsTheDefaultTrackWhenTheFlaggedDefaultTracksCodecIsUnknown() {
    var unknownCodec = english("ac3", STEREO).codec(Optional.empty()).codecString(Optional.empty());
    var session =
        rig.createSession(
            sessionWith(english("ac3", SURROUND), unknownCodec.isDefault(true))
                .declaration(declaring()));

    assertDefaultTrack(session, 1, Delivery.encoded("aac", 2));
  }

  @Test
  @DisplayName(
      "Should direct-play the flagged default track when a lossless track would rank above it over"
          + " HLS")
  void shouldDirectPlayTheFlaggedDefaultTrackWhenALosslessTrackWouldRankAboveItOverHls() {
    var matroska = List.of(SourceContainer.MATROSKA);
    var declaration =
        ClientCapabilityDeclaration.builder()
            .video(List.of(h264EntryBuilder().directPlayContainers(matroska).build()))
            .audio(
                List.of(
                    aacEntryBuilder().directPlayContainers(matroska).build(),
                    audioEntryBuilder(AudioCodec.FLAC)
                        .maxChannels(8)
                        .directPlayContainers(matroska)
                        .build()))
            .selectsAudioTrackInDirectPlay(true)
            .build();

    var session =
        rig.createSession(
            sessionWith(english("aac", STEREO).isDefault(true), english("flac", SURROUND))
                .probe(directPlayableProbeBuilder())
                .options(StreamingOptions.builder().quality(VideoQuality.ORIGINAL))
                .videoFormatConstraint(VideoFormatConstraint.DIRECT_PLAY_OR_COPY_OR_ENCODE)
                .declaration(declaration));

    assertThat(session.getDelivery()).isEqualTo(StreamDelivery.DIRECT_PLAY);
    assertThat(session.getDirectPlayAudioTrackPosition()).hasValue(0);
  }

  @Test
  @DisplayName("Should play the main track when a commentary track is flagged default beside it")
  void shouldPlayTheMainTrackWhenACommentaryTrackIsFlaggedDefaultBesideIt() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).comment(Optional.of(true)),
                    english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName("Should play the first commentary track when the file holds only commentary tracks")
  void shouldPlayTheFirstCommentaryTrackWhenTheFileHoldsOnlyCommentaryTracks() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", STEREO).comment(Optional.of(true)),
                    english("ac3", SURROUND).comment(Optional.of(true)))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 1, Delivery.copied("ac3", 2));
  }

  @Test
  @DisplayName("Should pass over a track titled English (DVS) when it is flagged default")
  void shouldPassOverATrackTitledEnglishDvsWhenItIsFlaggedDefault() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).title(Optional.of("English (DVS)")),
                    english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName("Should pass over a track titled Music & Effects when it is flagged default")
  void shouldPassOverATrackTitledMusicAndEffectsWhenItIsFlaggedDefault() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND).isDefault(true).title(Optional.of("Music & Effects")),
                    english("ac3", SURROUND))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 6));
  }

  @Test
  @DisplayName("Should play a track titled Director's Cut when it is flagged default")
  void shouldPlayATrackTitledDirectorsCutWhenItIsFlaggedDefault() {
    var session =
        rig.createSession(
            sessionWith(
                    english("ac3", SURROUND),
                    english("ac3", SURROUND).isDefault(true).title(Optional.of("Director's Cut")))
                .declaration(declaring(upTo(AudioCodec.AC3, 6))));

    assertDefaultTrack(session, 2, Delivery.copied("ac3", 6));
  }

  static Stream<List<OrderedTrack>> ordersOfAacTrueHdAndAc3() {
    var aac = OrderedTrack.FLAGGED_AAC_STEREO;
    var trueHd = OrderedTrack.TRUEHD_SEVEN_ONE;
    var ac3 = OrderedTrack.AC3_SURROUND;
    return Stream.of(
        List.of(aac, trueHd, ac3),
        List.of(aac, ac3, trueHd),
        List.of(trueHd, aac, ac3),
        List.of(trueHd, ac3, aac),
        List.of(ac3, aac, trueHd),
        List.of(ac3, trueHd, aac));
  }

  static Stream<List<OrderedTrack>> ordersOfTwoFlacCopiesBesideAFlaggedAacTrack() {
    var aac = OrderedTrack.FLAGGED_AAC_STEREO;
    return Stream.of(
        List.of(aac, OrderedTrack.FLAC_STEREO, OrderedTrack.FLAC_SURROUND),
        List.of(aac, OrderedTrack.FLAC_SURROUND, OrderedTrack.FLAC_STEREO));
  }

  // #503 and ADR 0115: a 7.1 track goes to FLAC 7.1 under an entry of 8 channels, to FLAC 5.1
  // under an entry of 6 or 7, and to E-AC-3 5.1 under a smaller entry or none.
  static Stream<FlacMaximumCase> flacMaximumsBesideATrueHd71Track() {
    return Stream.of(
        FlacMaximumCase.builder()
            .flacMaximum(OptionalInt.of(8))
            .streamIndex(1)
            .delivery(Delivery.encoded("flac", 8))
            .build(),
        FlacMaximumCase.builder()
            .flacMaximum(OptionalInt.of(7))
            .streamIndex(1)
            .delivery(Delivery.encoded("flac", 6))
            .build(),
        FlacMaximumCase.builder()
            .flacMaximum(OptionalInt.of(6))
            .streamIndex(1)
            .delivery(Delivery.encoded("flac", 6))
            .build(),
        FlacMaximumCase.builder()
            .flacMaximum(OptionalInt.of(5))
            .streamIndex(2)
            .delivery(Delivery.copied("ac3", 6))
            .build(),
        FlacMaximumCase.builder()
            .flacMaximum(OptionalInt.empty())
            .streamIndex(2)
            .delivery(Delivery.copied("ac3", 6))
            .build());
  }

  static Stream<AtmosCase> tracksOutsideTheAtmosException() {
    var trueHdWithAtmos = trueHd(SEVEN_ONE).audioProfile(Optional.of(TRUEHD_ATMOS));
    var eac3WithAtmos = english("eac3", SURROUND).audioProfile(Optional.of(EAC3_ATMOS));
    var copiesEac3 = declaring(upTo(AudioCodec.EAC3, 6), upTo(AudioCodec.FLAC, 8));
    return Stream.of(
        AtmosCase.builder()
            .scenario("the E-AC-3 track with Atmos in another language")
            .trueHd(() -> trueHdWithAtmos.build().toBuilder())
            .eac3(() -> eac3WithAtmos.build().toBuilder().language(Optional.of("fre")))
            .declaration(copiesEac3)
            .build(),
        AtmosCase.builder()
            .scenario("an E-AC-3 track without Atmos")
            .trueHd(() -> trueHdWithAtmos.build().toBuilder())
            .eac3(() -> english("eac3", SURROUND))
            .declaration(copiesEac3)
            .build(),
        AtmosCase.builder()
            .scenario("a TrueHD track without Atmos")
            .trueHd(() -> trueHd(SEVEN_ONE))
            .eac3(() -> eac3WithAtmos.build().toBuilder())
            .declaration(copiesEac3)
            .build(),
        AtmosCase.builder()
            .scenario(
                "an E-AC-3 track with Atmos that the declaration does not let the server copy")
            .trueHd(() -> trueHdWithAtmos.build().toBuilder())
            .eac3(() -> eac3WithAtmos.build().toBuilder())
            .declaration(declaring(upTo(AudioCodec.FLAC, 8)))
            .build());
  }

  static Stream<LanguageTags> tagsOfTwoLanguages() {
    return Stream.of(
        new LanguageTags(Optional.of("sco"), Optional.of("gsw")),
        new LanguageTags(Optional.empty(), Optional.of("gsw")),
        new LanguageTags(Optional.of("und"), Optional.of("gsw")),
        new LanguageTags(Optional.of("pt-BR"), Optional.of("pt-PT")));
  }

  static Stream<LanguageTags> tagsOfOneLanguage() {
    return Stream.of(
        new LanguageTags(Optional.of("en"), Optional.of("eng")),
        new LanguageTags(Optional.of("fre"), Optional.of("fra")),
        new LanguageTags(Optional.of("gsw"), Optional.of("GSW")),
        new LanguageTags(Optional.of("pt-BR"), Optional.of("pt_br")),
        new LanguageTags(Optional.empty(), Optional.of("und")),
        new LanguageTags(Optional.empty(), Optional.empty()));
  }

  static Stream<MarkedTrack> tracksThatAreNeverCandidates() {
    return Stream.of(
        new MarkedTrack(
            "a commentary flag", () -> english("flac", SURROUND).comment(Optional.of(true))),
        new MarkedTrack(
            "a commentary title",
            () -> english("flac", SURROUND).title(Optional.of("Director's Commentary"))),
        new MarkedTrack(
            "an audio description flag",
            () ->
                english("flac", SURROUND)
                    .audioProperties(
                        Optional.of(surroundProperties().visualImpaired(true).build()))),
        new MarkedTrack(
            "a music-and-effects title",
            () -> english("flac", SURROUND).title(Optional.of("Music and Effects"))),
        new MarkedTrack(
            "a music-and-effects flag",
            () ->
                english("flac", SURROUND)
                    .audioProperties(Optional.of(surroundProperties().cleanEffects(true).build()))),
        new MarkedTrack(
            "a dependent track",
            () ->
                english("flac", SURROUND)
                    .audioProperties(Optional.of(surroundProperties().dependent(true).build()))));
  }

  private static AudioSessionRig.SessionRequest.SessionRequestBuilder
      ac3AndFlacUnderAMaximumBitrateOf(int maxBitrate) {
    return sessionWith(
            english("ac3", SURROUND).isDefault(true).bitrate(OptionalLong.of(448_000)),
            english("flac", STEREO).bitrate(OptionalLong.of(1_500_000)))
        .videoBitrate(OptionalLong.of(4_000_000))
        .options(StreamingOptions.builder().quality(VideoQuality.AUTO).maxBitrate(maxBitrate))
        .declaration(declaring(upTo(AudioCodec.AC3, 6), upTo(AudioCodec.FLAC, 2)));
  }

  private static AudioSessionRig.SessionRequest.SessionRequestBuilder tracksTagged(
      LanguageTags tags) {
    return sessionWith(
            english("aac", STEREO).isDefault(true).language(tags.flaggedTrack()),
            english("flac", SURROUND).language(tags.otherTrack()))
        .declaration(declaring(upTo(AudioCodec.FLAC, 8)));
  }

  private static StreamingOptions.StreamingOptionsBuilder requesting(Language language) {
    return StreamingOptions.builder().quality(VideoQuality.AUTO).audioLanguage(language);
  }

  private void assertDefaultTrack(StreamSession session, int streamIndex, Delivery delivery) {
    var decision = session.getTranscodeDecision();
    assertThat(decision.audioStreamIndex()).hasValue(streamIndex);
    var audio =
        rig.transcodeExecutor().getStartedRequests().getFirst().transcodeDecision().audioDecision();
    assertThat(audio)
        .extracting(AudioDecision::mode, AudioDecision::codec, AudioDecision::channels)
        .containsExactly(delivery.mode(), delivery.codec(), delivery.channels());
  }

  private static StreamInfo.StreamInfoBuilder trueHd(TrackLayout layout) {
    return english("truehd", layout).bitDepth(OptionalInt.of(24));
  }

  private static StreamInfo.StreamInfoBuilder dts(TrackLayout layout, String profile) {
    return english("dts", layout).audioProfile(Optional.of(profile));
  }

  private static AudioStreamProperties.AudioStreamPropertiesBuilder surroundProperties() {
    return AudioStreamProperties.builder().channelLayout(Optional.of(SURROUND.name()));
  }

  private record Delivery(@NonNull AudioMode mode, @NonNull String codec, int channels) {

    static Delivery copied(String codec, int channels) {
      return new Delivery(AudioMode.COPY, codec, channels);
    }

    static Delivery encoded(String codec, int channels) {
      return new Delivery(AudioMode.TRANSCODE, codec, channels);
    }
  }

  enum OrderedTrack {
    FLAGGED_AAC_STEREO,
    TRUEHD_SEVEN_ONE,
    AC3_SURROUND,
    FLAC_STEREO,
    FLAC_SURROUND;

    StreamInfo.StreamInfoBuilder track() {
      return switch (this) {
        case FLAGGED_AAC_STEREO -> english("aac", STEREO).isDefault(true);
        case TRUEHD_SEVEN_ONE -> trueHd(SEVEN_ONE);
        case AC3_SURROUND -> english("ac3", SURROUND);
        case FLAC_STEREO -> english("flac", STEREO);
        case FLAC_SURROUND -> english("flac", SURROUND);
      };
    }
  }

  @Builder
  private record FlacMaximumCase(
      @NonNull OptionalInt flacMaximum, int streamIndex, @NonNull Delivery delivery) {

    @Override
    public String toString() {
      return flacMaximum.isPresent()
          ? "a FLAC entry of " + flacMaximum.getAsInt() + " channels"
          : "no FLAC entry";
    }
  }

  @Builder
  private record AtmosCase(
      @NonNull String scenario,
      @NonNull Supplier<StreamInfo.StreamInfoBuilder> trueHd,
      @NonNull Supplier<StreamInfo.StreamInfoBuilder> eac3,
      @NonNull ClientCapabilityDeclaration declaration) {

    @Override
    public String toString() {
      return scenario;
    }
  }

  private record LanguageTags(
      @NonNull Optional<String> flaggedTrack, @NonNull Optional<String> otherTrack) {

    @Override
    public String toString() {
      return flaggedTrack.orElse("untagged") + " beside " + otherTrack.orElse("untagged");
    }
  }

  private record MarkedTrack(
      @NonNull String scenario, @NonNull Supplier<StreamInfo.StreamInfoBuilder> track) {

    @Override
    public String toString() {
      return scenario;
    }
  }
}
