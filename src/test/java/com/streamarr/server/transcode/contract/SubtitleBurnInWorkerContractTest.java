package com.streamarr.server.transcode.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor.Type;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.streamarr.transcode.v1.VideoDecision;
import com.streamarr.transcode.v1.WorkerCapabilities;
import java.util.List;
import java.util.Optional;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

// ADR 0097 decides that a selected image subtitle is burned into the video, and ADR 0075 that a
// worker advertises each new operation of the contract.
@Tag("UnitTest")
@DisplayName("Subtitle Burn-In Worker Contract Tests")
class SubtitleBurnInWorkerContractTest {

  private static final FileDescriptor CONTRACT = VideoDecision.getDescriptor().getFile();
  private static final String IMAGE_SUBTITLE_FORMAT =
      CONTRACT.getPackage() + ".ImageSubtitleFormat";
  private static final String BURNED_IN_SUBTITLE = CONTRACT.getPackage() + ".BurnedInSubtitle";

  @Test
  @DisplayName(
      "Should name PGS, VobSub and DVB as the image subtitle formats when a worker or a job names"
          + " a format")
  void shouldNamePgsVobSubAndDvbAsTheImageSubtitleFormatsWhenAWorkerOrAJobNamesAFormat() {
    var formats = Optional.ofNullable(CONTRACT.findEnumTypeByName("ImageSubtitleFormat"));

    assertThat(formats.map(SubtitleBurnInWorkerContractTest::values))
        .hasValue(
            List.of(
                tuple("IMAGE_SUBTITLE_FORMAT_UNSPECIFIED", 0),
                tuple("IMAGE_SUBTITLE_FORMAT_PGS", 1),
                tuple("IMAGE_SUBTITLE_FORMAT_VOBSUB", 2),
                tuple("IMAGE_SUBTITLE_FORMAT_DVB", 3)));
  }

  @Test
  @DisplayName(
      "Should list each image subtitle format that the worker burns in among the worker's"
          + " capabilities when a worker registers")
  void shouldListEachImageSubtitleFormatThatTheWorkerBurnsInAmongItsCapabilitiesWhenRegistering() {
    var burnInFormats = wireShapeOf(WorkerCapabilities.getDescriptor(), "burn_in_subtitle_formats");

    assertThat(burnInFormats)
        .hasValue(tuple("burn_in_subtitle_formats", 10, IMAGE_SUBTITLE_FORMAT, "repeated"));
  }

  @Test
  @DisplayName(
      "Should carry the burned-in subtitle in the video decision when a job burns a subtitle into"
          + " its video")
  void shouldCarryTheBurnedInSubtitleInTheVideoDecisionWhenAJobBurnsASubtitleIntoItsVideo() {
    var burnedInSubtitle = wireShapeOf(VideoDecision.getDescriptor(), "burned_in_subtitle");

    assertThat(burnedInSubtitle)
        .hasValue(tuple("burned_in_subtitle", 24, BURNED_IN_SUBTITLE, "singular"));
  }

  @Test
  @DisplayName(
      "Should name the source stream with presence and the stream's image subtitle format when a"
          + " job burns in a subtitle")
  void shouldNameTheSourceStreamWithPresenceAndItsImageSubtitleFormatWhenAJobBurnsInASubtitle() {
    var burnedInSubtitle = Optional.ofNullable(CONTRACT.findMessageTypeByName("BurnedInSubtitle"));

    assertThat(burnedInSubtitle.map(SubtitleBurnInWorkerContractTest::wireShapes))
        .hasValue(
            List.of(
                tuple("stream_index", 1, "UINT32", "optional"),
                tuple("format", 2, IMAGE_SUBTITLE_FORMAT, "singular")));
  }

  private static Optional<Tuple> wireShapeOf(Descriptor message, String fieldName) {
    return Optional.ofNullable(message.findFieldByName(fieldName))
        .map(SubtitleBurnInWorkerContractTest::wireShape);
  }

  private static List<Tuple> wireShapes(Descriptor message) {
    return message.getFields().stream().map(SubtitleBurnInWorkerContractTest::wireShape).toList();
  }

  // Each tuple holds what a renamed, renumbered or retyped field changes on the wire: the field's
  // name, number, type and how often it occurs.
  private static Tuple wireShape(FieldDescriptor field) {
    return tuple(field.getName(), field.getNumber(), typeOf(field), occurrenceOf(field));
  }

  private static String typeOf(FieldDescriptor field) {
    return switch (field.getType()) {
      case MESSAGE -> field.getMessageType().getFullName();
      case ENUM -> field.getEnumType().getFullName();
      default -> field.getType().name();
    };
  }

  private static String occurrenceOf(FieldDescriptor field) {
    if (field.isRepeated()) {
      return "repeated";
    }

    if (field.getType() != Type.MESSAGE && field.hasPresence()) {
      return "optional";
    }

    return "singular";
  }

  private static List<Tuple> values(EnumDescriptor type) {
    return type.getValues().stream()
        .map(value -> tuple(value.getName(), value.getNumber()))
        .toList();
  }
}
