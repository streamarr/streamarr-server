package com.streamarr.server.transcode.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor.Type;
import com.google.protobuf.UnknownFieldSet;
import com.streamarr.transcode.v1.AudioDecision;
import com.streamarr.transcode.v1.AudioFeature;
import com.streamarr.transcode.v1.AudioMode;
import com.streamarr.transcode.v1.AudioRendition;
import com.streamarr.transcode.v1.AudioRenditionSegment;
import com.streamarr.transcode.v1.AudioRenditions;
import com.streamarr.transcode.v1.SegmentContentType;
import com.streamarr.transcode.v1.SegmentUploadMetadata;
import com.streamarr.transcode.v1.TranscodeDecision;
import com.streamarr.transcode.v1.WorkerCapabilities;
import java.util.List;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// ADR 0043 decides that every running job attempt writes every audio rendition and that the
// server keeps the first delivery of each audio segment. ADR 0075 decides that a worker
// advertises each new operation of the contract.
@Tag("UnitTest")
@DisplayName("Audio Rendition Worker Contract Tests")
class AudioRenditionWorkerContractTest {

  private static final int MULTIPLEXED_AUDIO_FIELD = 3;
  private static final int CONTENT_TYPE_FIELD = 8;

  @Test
  @DisplayName(
      "Should carry either the multiplexed audio decision or the audio renditions when a job"
          + " describes its audio")
  void shouldCarryEitherTheMultiplexedAudioDecisionOrTheAudioRenditionsWhenAJobDescribesItsAudio() {
    var audioDelivery = membersOfOneof(TranscodeDecision.getDescriptor(), "audio_delivery");

    assertThat(audioDelivery)
        .containsExactly(
            tuple("audio", MULTIPLEXED_AUDIO_FIELD, AudioDecision.getDescriptor().getFullName()),
            tuple("audio_renditions", 8, AudioRenditions.getDescriptor().getFullName()));
  }

  @Test
  @DisplayName(
      "Should exchange the multiplexed audio decision with a peer that knows no audio renditions"
          + " when a job multiplexes its audio")
  void
      shouldExchangeTheMultiplexedAudioDecisionWithAPeerThatKnowsNoAudioRenditionsWhenAJobMultiplexesItsAudio()
          throws Exception {
    var audio = AudioDecision.newBuilder().setMode(AudioMode.AUDIO_MODE_COPY).setStreamIndex(1);
    var bytesOfAPeerWithoutAudioRenditions =
        UnknownFieldSet.newBuilder()
            .addField(
                MULTIPLEXED_AUDIO_FIELD,
                UnknownFieldSet.Field.newBuilder()
                    .addLengthDelimited(audio.build().toByteString())
                    .build())
            .build()
            .toByteString();

    var decoded = TranscodeDecision.parseFrom(bytesOfAPeerWithoutAudioRenditions);
    var encoded = TranscodeDecision.newBuilder().setAudio(audio).build().toByteString();

    assertThat(decoded.getAudioDeliveryCase()).isEqualTo(TranscodeDecision.AudioDeliveryCase.AUDIO);
    assertThat(decoded.getAudio()).isEqualTo(audio.build());
    assertThat(encoded).isEqualTo(bytesOfAPeerWithoutAudioRenditions);
  }

  @Test
  @DisplayName(
      "Should key each audio rendition by its source stream index and name the default track's"
          + " stream when a job lists its audio renditions")
  void
      shouldKeyEachAudioRenditionByItsSourceStreamIndexAndNameTheDefaultTracksStreamWhenAJobListsItsAudioRenditions() {
    var renditions = AudioRenditions.getDescriptor().findFieldByName("renditions_by_stream_index");

    assertThat(fields(AudioRenditions.getDescriptor()))
        .containsExactly(
            tuple("renditions_by_stream_index", 1, Type.MESSAGE, true),
            tuple("default_track_stream_index", 2, Type.UINT32, false));
    assertThat(renditions.isMapField()).isTrue();
    assertThat(renditions.getMessageType().findFieldByName("key").getType()).isEqualTo(Type.UINT32);
    assertThat(renditions.getMessageType().findFieldByName("value").getMessageType().getFullName())
        .isEqualTo(AudioRendition.getDescriptor().getFullName());
    assertThat(fields(AudioRendition.getDescriptor()))
        .containsExactly(tuple("decision", 1, Type.MESSAGE, false));
    assertThat(
            AudioRendition.getDescriptor()
                .findFieldByName("decision")
                .getMessageType()
                .getFullName())
        .isEqualTo(AudioDecision.getDescriptor().getFullName());
  }

  @Test
  @DisplayName(
      "Should tell a default track on stream 0 from a missing default track when a job lists its"
          + " audio renditions")
  void shouldTellADefaultTrackOnStream0FromAMissingDefaultTrackWhenAJobListsItsAudioRenditions()
      throws Exception {
    var withoutADefaultTrack =
        AudioRenditions.newBuilder()
            .putRenditionsByStreamIndex(0, AudioRendition.getDefaultInstance())
            .build();
    var withTheDefaultTrackOnStream0 =
        withoutADefaultTrack.toBuilder().setDefaultTrackStreamIndex(0).build();

    var received = AudioRenditions.parseFrom(withTheDefaultTrackOnStream0.toByteString());
    var receivedWithoutADefaultTrack =
        AudioRenditions.parseFrom(withoutADefaultTrack.toByteString());

    assertThat(received.hasDefaultTrackStreamIndex()).isTrue();
    assertThat(received.getDefaultTrackStreamIndex()).isZero();
    assertThat(receivedWithoutADefaultTrack.hasDefaultTrackStreamIndex()).isFalse();
  }

  @Test
  @DisplayName(
      "Should name either the variant segment's content type or the audio rendition's stream when"
          + " a worker uploads a segment")
  void
      shouldNameEitherTheVariantSegmentsContentTypeOrTheAudioRenditionsStreamWhenAWorkerUploadsASegment() {
    var content = membersOfOneof(SegmentUploadMetadata.getDescriptor(), "content");

    assertThat(content)
        .containsExactly(
            tuple(
                "content_type",
                CONTENT_TYPE_FIELD,
                SegmentContentType.getDescriptor().getFullName()),
            tuple(
                "audio_rendition_segment",
                12,
                AudioRenditionSegment.getDescriptor().getFullName()));
    assertThat(fields(AudioRenditionSegment.getDescriptor()))
        .containsExactly(tuple("stream_index", 1, Type.UINT32, false));
    assertThat(values(SegmentContentType.getDescriptor()))
        .containsExactly(
            tuple("SEGMENT_CONTENT_TYPE_UNSPECIFIED", 0),
            tuple("SEGMENT_CONTENT_TYPE_VIDEO_MP2T", 1),
            tuple("SEGMENT_CONTENT_TYPE_VIDEO_MP4", 2));
  }

  @Test
  @DisplayName(
      "Should tell a segment of the rendition on stream 0 from a segment that names no stream when"
          + " a worker uploads an audio rendition's segment")
  void
      shouldTellASegmentOfTheRenditionOnStream0FromASegmentThatNamesNoStreamWhenAWorkerUploadsAnAudioRenditionsSegment()
          throws Exception {
    var ofStream0 = AudioRenditionSegment.newBuilder().setStreamIndex(0).build();
    var withoutAStream = AudioRenditionSegment.getDefaultInstance();

    var received = AudioRenditionSegment.parseFrom(ofStream0.toByteString());
    var receivedWithoutAStream = AudioRenditionSegment.parseFrom(withoutAStream.toByteString());

    assertThat(received.hasStreamIndex()).isTrue();
    assertThat(received.getStreamIndex()).isZero();
    assertThat(receivedWithoutAStream.hasStreamIndex()).isFalse();
  }

  @Test
  @DisplayName(
      "Should exchange a variant segment's content type with a peer that knows no audio"
          + " renditions when a worker uploads the variant's segment")
  void
      shouldExchangeAVariantSegmentsContentTypeWithAPeerThatKnowsNoAudioRenditionsWhenAWorkerUploadsTheVariantsSegment()
          throws Exception {
    var bytesOfAPeerWithoutAudioRenditions =
        UnknownFieldSet.newBuilder()
            .addField(
                CONTENT_TYPE_FIELD,
                UnknownFieldSet.Field.newBuilder()
                    .addVarint(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4_VALUE)
                    .build())
            .build()
            .toByteString();

    var decoded = SegmentUploadMetadata.parseFrom(bytesOfAPeerWithoutAudioRenditions);
    var encoded =
        SegmentUploadMetadata.newBuilder()
            .setContentType(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4)
            .build()
            .toByteString();

    assertThat(decoded.getContentCase()).isEqualTo(SegmentUploadMetadata.ContentCase.CONTENT_TYPE);
    assertThat(decoded.getContentType())
        .isEqualTo(SegmentContentType.SEGMENT_CONTENT_TYPE_VIDEO_MP4);
    assertThat(encoded).isEqualTo(bytesOfAPeerWithoutAudioRenditions);
  }

  @Test
  @DisplayName(
      "Should list the audio rendition feature among the worker's capabilities when a worker"
          + " registers")
  void shouldListTheAudioRenditionFeatureAmongTheWorkersCapabilitiesWhenAWorkerRegisters() {
    var features = WorkerCapabilities.getDescriptor().findFieldByName("audio_features");

    assertThat(features).isNotNull();
    assertThat(field(features)).isEqualTo(tuple("audio_features", 8, Type.ENUM, true));
    assertThat(features.getEnumType().getFullName())
        .isEqualTo(AudioFeature.getDescriptor().getFullName());
    assertThat(values(AudioFeature.getDescriptor()))
        .containsExactly(
            tuple("AUDIO_FEATURE_UNSPECIFIED", 0), tuple("AUDIO_FEATURE_RENDITIONS", 1));
  }

  private static List<Tuple> membersOfOneof(Descriptor message, String oneofName) {
    return message.getRealOneofs().stream()
        .filter(oneof -> oneof.getName().equals(oneofName))
        .flatMap(oneof -> oneof.getFields().stream())
        .map(member -> tuple(member.getName(), member.getNumber(), typeName(member)))
        .toList();
  }

  private static String typeName(FieldDescriptor field) {
    return switch (field.getType()) {
      case MESSAGE -> field.getMessageType().getFullName();
      case ENUM -> field.getEnumType().getFullName();
      default -> field.getType().name();
    };
  }

  private static List<Tuple> fields(Descriptor message) {
    return message.getFields().stream().map(AudioRenditionWorkerContractTest::field).toList();
  }

  private static Tuple field(FieldDescriptor field) {
    return tuple(field.getName(), field.getNumber(), field.getType(), field.isRepeated());
  }

  private static List<Tuple> values(EnumDescriptor type) {
    return type.getValues().stream()
        .map(value -> tuple(value.getName(), value.getNumber()))
        .toList();
  }
}
