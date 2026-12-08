package com.streamarr.server.transcode.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor.Type;
import com.streamarr.transcode.v1.AudioDecision;
import com.streamarr.transcode.v1.AudioFeature;
import com.streamarr.transcode.v1.AudioRendition;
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

  @Test
  @DisplayName(
      "Should give each audio rendition a label, its own audio decision and the default track"
          + " mark when a job lists its audio renditions")
  void
      shouldGiveEachAudioRenditionALabelItsOwnAudioDecisionAndTheDefaultTrackMarkWhenAJobListsItsAudioRenditions() {
    var renditions = TranscodeDecision.getDescriptor().findFieldByName("audio_renditions");

    assertThat(renditions).isNotNull();
    assertThat(field(renditions)).isEqualTo(tuple("audio_renditions", 8, Type.MESSAGE, true));
    assertThat(renditions.getMessageType().getFullName())
        .isEqualTo(AudioRendition.getDescriptor().getFullName());
    assertThat(fields(AudioRendition.getDescriptor()))
        .containsExactly(
            tuple("rendition_label", 1, Type.STRING, false),
            tuple("decision", 2, Type.MESSAGE, false),
            tuple("default_track", 3, Type.BOOL, false));
    assertThat(
            AudioRendition.getDescriptor()
                .findFieldByName("decision")
                .getMessageType()
                .getFullName())
        .isEqualTo(AudioDecision.getDescriptor().getFullName());
  }

  @Test
  @DisplayName(
      "Should name the audio rendition and the audio content type when a worker uploads a"
          + " rendition's segment")
  void shouldNameTheAudioRenditionAndTheAudioContentTypeWhenAWorkerUploadsARenditionsSegment() {
    var label = SegmentUploadMetadata.getDescriptor().findFieldByName("audio_rendition_label");

    assertThat(label).isNotNull();
    assertThat(field(label)).isEqualTo(tuple("audio_rendition_label", 12, Type.STRING, false));
    assertThat(values(SegmentContentType.getDescriptor()))
        .containsExactly(
            tuple("SEGMENT_CONTENT_TYPE_UNSPECIFIED", 0),
            tuple("SEGMENT_CONTENT_TYPE_VIDEO_MP2T", 1),
            tuple("SEGMENT_CONTENT_TYPE_VIDEO_MP4", 2),
            tuple("SEGMENT_CONTENT_TYPE_AUDIO_MP4", 3));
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
