package com.streamarr.server.services.streaming;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.protobuf.ProtocolMessageEnum;
import com.streamarr.instances.v1.ActiveStreamsSnapshotProto;
import com.streamarr.playback.v1.PlaybackDecisionProto;
import com.streamarr.playback.v1.PlaybackSessionProto;
import com.streamarr.server.domain.streaming.BitstreamRewrite;
import com.streamarr.server.domain.streaming.CapabilityEntryDelivery;
import com.streamarr.server.domain.streaming.ChromaSubsampling;
import com.streamarr.server.domain.streaming.CompatibleBase;
import com.streamarr.server.domain.streaming.DecisionReason;
import com.streamarr.server.domain.streaming.DolbyVisionEnhancementLayer;
import com.streamarr.server.domain.streaming.ImageSubtitleFormat;
import com.streamarr.server.domain.streaming.PlaybackState;
import com.streamarr.server.domain.streaming.Presence;
import com.streamarr.server.domain.streaming.ProbeError;
import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.TranscodeMode;
import com.streamarr.server.domain.streaming.VideoCodecProfile;
import com.streamarr.server.domain.streaming.VideoQuality;
import com.streamarr.server.domain.streaming.VideoRange;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatChange;
import com.streamarr.server.services.streaming.playbacksession.PlaybackFormatFailure;
import com.streamarr.server.services.streaming.playbacksession.SwitchedTrack;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Protobuf Enums Tests")
class ProtobufEnumsTest {

  static Stream<EnumPair<?, ?>> enumPairs() {
    return Stream.of(
        new EnumPair<>(PlaybackDelivery.class, PlaybackDecisionProto.PlaybackDelivery.class),
        new EnumPair<>(VideoRange.class, PlaybackDecisionProto.VideoRange.class),
        new EnumPair<>(VideoCodecProfile.class, PlaybackDecisionProto.VideoCodecProfile.class),
        new EnumPair<>(ChromaSubsampling.class, PlaybackDecisionProto.ChromaSubsampling.class),
        new EnumPair<>(CompatibleBase.class, PlaybackDecisionProto.CompatibleBase.class),
        new EnumPair<>(Presence.class, PlaybackDecisionProto.Presence.class),
        new EnumPair<>(
            DolbyVisionEnhancementLayer.class,
            PlaybackDecisionProto.DolbyVisionEnhancementLayer.class),
        new EnumPair<>(BitstreamRewrite.class, PlaybackDecisionProto.BitstreamRewrite.class),
        new EnumPair<>(
            CapabilityEntryDelivery.class, PlaybackDecisionProto.CapabilityEntryDelivery.class),
        new EnumPair<>(DecisionReason.class, PlaybackDecisionProto.DecisionReason.class),
        new EnumPair<>(PlaybackState.class, ActiveStreamsSnapshotProto.PlaybackState.class),
        new EnumPair<>(VideoQuality.class, PlaybackSessionProto.VideoQuality.class),
        new EnumPair<>(PlaybackFormatChange.class, PlaybackSessionProto.PlaybackFormatChange.class),
        new EnumPair<>(SwitchedTrack.class, PlaybackSessionProto.SwitchedTrack.class),
        new EnumPair<>(ImageSubtitleFormat.class, PlaybackSessionProto.ImageSubtitleFormat.class),
        new EnumPair<>(
            PlaybackFormatFailure.class, PlaybackSessionProto.PlaybackFormatFailure.class),
        new EnumPair<>(ProbeError.class, PlaybackSessionProto.ProbeError.class),
        new EnumPair<>(TranscodeMode.class, PlaybackSessionProto.TranscodeMode.class),
        new EnumPair<>(SourceContainer.class, PlaybackSessionProto.SourceContainer.class),
        new EnumPair<>(
            OriginalDocumentFormat.class, PlaybackSessionProto.OriginalDocumentFormat.class));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("enumPairs")
  @DisplayName("Should read back every constant of a Java enum when it travels as a message")
  <E extends Enum<E>, P extends Enum<P> & ProtocolMessageEnum>
      void shouldReadBackEveryConstantOfAJavaEnumWhenItTravelsAsAMessage(EnumPair<E, P> pair) {
    for (var constant : pair.java().getEnumConstants()) {
      var message = ProtobufEnums.toProtobuf(constant, pair.protobuf());

      assertThat(ProtobufEnums.fromProtobuf(message, pair.java())).contains(constant);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("enumPairs")
  @DisplayName(
      "Should name a Java constant for every protobuf value when it is not the unspecified value")
  <E extends Enum<E>, P extends Enum<P> & ProtocolMessageEnum>
      void shouldNameAJavaConstantForEveryProtobufValueWhenItIsNotTheUnspecifiedValue(
          EnumPair<E, P> pair) {
    var specified =
        Arrays.stream(pair.protobuf().getEnumConstants())
            .filter(value -> !value.name().equals("UNRECOGNIZED"))
            .filter(value -> value.getNumber() != 0)
            .toList();

    assertThat(specified)
        .isNotEmpty()
        .allSatisfy(
            value -> assertThat(ProtobufEnums.fromProtobuf(value, pair.java())).isPresent());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("enumPairs")
  @DisplayName(
      "Should read the unspecified value as the Java constant of that name, or as none when the"
          + " Java enum has none")
  <E extends Enum<E>, P extends Enum<P> & ProtocolMessageEnum>
      void shouldReadTheUnspecifiedValueAsTheJavaConstantOfThatNameOrNoneWhenTheJavaEnumHasNone(
          EnumPair<E, P> pair) {
    var unspecified =
        Arrays.stream(pair.protobuf().getEnumConstants())
            .filter(value -> !value.name().equals("UNRECOGNIZED"))
            .filter(value -> value.getNumber() == 0)
            .findFirst()
            .orElseThrow();
    var sameName =
        Arrays.stream(pair.java().getEnumConstants())
            .filter(constant -> constant.name().equals("UNSPECIFIED"))
            .findFirst();

    assertThat(ProtobufEnums.fromProtobuf(unspecified, pair.java())).isEqualTo(sameName);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("enumPairs")
  @DisplayName("Should refuse a protobuf value when this server instance does not know it")
  <E extends Enum<E>, P extends Enum<P> & ProtocolMessageEnum>
      void shouldRefuseAProtobufValueWhenThisServerInstanceDoesNotKnowIt(EnumPair<E, P> pair) {
    var unrecognized = Enum.valueOf(pair.protobuf(), "UNRECOGNIZED");
    var java = pair.java();

    assertThatThrownBy(() -> ProtobufEnums.fromProtobuf(unrecognized, java))
        .isInstanceOf(IllegalArgumentException.class);
  }

  record EnumPair<E extends Enum<E>, P extends Enum<P> & ProtocolMessageEnum>(
      Class<E> java, Class<P> protobuf) {

    @Override
    public String toString() {
      return java.getSimpleName();
    }
  }
}
