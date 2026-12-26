package com.streamarr.server.transcode.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumDescriptor;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor.Type;
import com.google.protobuf.Duration;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptPurpose;
import com.streamarr.transcode.v1.JobAttemptStopReason;
import com.streamarr.transcode.v1.JobAttemptStopped;
import com.streamarr.transcode.v1.PreemptionPolicy;
import com.streamarr.transcode.v1.StartVariantCommand;
import com.streamarr.transcode.v1.UpdateViewerStatusCommand;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.ViewerStatus;
import com.streamarr.transcode.v1.ViewerStatus.ViewerPositionCase;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerSessionAccepted;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Viewer Status Worker Contract Tests")
class ViewerStatusWorkerContractTest {

  @Test
  @DisplayName(
      "Should tell a viewer at the start of the media apart from an unknown position when the"
          + " server sends the viewer's status")
  void shouldTellViewerAtStartOfMediaApartFromUnknownPositionWhenServerSendsViewerStatus()
      throws Exception {
    var atTheStart = Duration.getDefaultInstance();
    var advancing = ViewerStatus.newBuilder().setAdvancingMediaTime(atTheStart).build();
    var standing = ViewerStatus.newBuilder().setStandingMediaTime(atTheStart).build();
    var unknown = ViewerStatus.getDefaultInstance();

    assertThat(List.of(received(advancing), received(standing), received(unknown)))
        .extracting(ViewerStatus::getViewerPositionCase)
        .containsExactly(
            ViewerPositionCase.ADVANCING_MEDIA_TIME,
            ViewerPositionCase.STANDING_MEDIA_TIME,
            ViewerPositionCase.VIEWERPOSITION_NOT_SET);
  }

  @Test
  @DisplayName(
      "Should give no viewer status and no preemption policy when a server that sends no viewer"
          + " status starts a job attempt")
  void shouldGiveNoViewerStatusAndNoPreemptionPolicyWhenServerSendingNoneStartsJobAttempt()
      throws Exception {
    var earlier = StartVariantCommand.newBuilder().setJob(VariantJob.getDefaultInstance()).build();

    var parsed = StartVariantCommand.parseFrom(earlier.toByteArray());

    assertThat(parsed.hasViewerStatus()).isFalse();
    assertThat(parsed.getViewerStatus().getRequestedVariantRuns()).isFalse();
    assertThat(parsed.getPreemptionPolicy())
        .isEqualTo(PreemptionPolicy.PREEMPTION_POLICY_UNSPECIFIED);
    assertThat(WorkerSessionAccepted.getDefaultInstance().getSendsViewerStatus()).isFalse();
  }

  @Test
  @DisplayName(
      "Should claim no choice of pauses and no made room when a worker that uses no viewer status"
          + " registers and reports a stop")
  void shouldClaimNoChoiceOfPausesAndNoMadeRoomWhenWorkerUsingNoViewerStatusReportsStop()
      throws Exception {
    var earlier = JobAttemptStopped.newBuilder().setJobAttemptId(uuid(UUID.randomUUID())).build();

    assertThat(JobAttemptStopped.parseFrom(earlier.toByteArray()).getReason())
        .isEqualTo(JobAttemptStopReason.JOB_ATTEMPT_STOP_REASON_UNSPECIFIED);
    assertThat(WorkerCapabilities.getDefaultInstance().getChoosesPausesAndMakesRoom()).isFalse();
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when publishing the"
          + " viewer's status")
  void shouldKeepFieldNumbersAndTypesThatWorkersBuildAgainstWhenPublishingViewerStatus() {
    var viewerStatus = ViewerStatus.getDescriptor();

    assertThat(viewerStatus.getFields())
        .extracting(
            FieldDescriptor::getName,
            FieldDescriptor::getNumber,
            FieldDescriptor::getType,
            ViewerStatusWorkerContractTest::oneofName)
        .containsExactly(
            tuple("revision", 1, Type.UINT64, ""),
            tuple("purpose", 2, Type.ENUM, ""),
            tuple("seek_waits_for_first_media_segment", 3, Type.BOOL, ""),
            tuple("advancing_media_time", 4, Type.MESSAGE, "viewer_position"),
            tuple("standing_media_time", 5, Type.MESSAGE, "viewer_position"),
            tuple("requested_variant_runs", 6, Type.BOOL, ""));
    assertThat(values(JobAttemptPurpose.getDescriptor()))
        .containsExactly(
            "0 JOB_ATTEMPT_PURPOSE_UNSPECIFIED",
            "1 JOB_ATTEMPT_PURPOSE_NEEDED_VARIANT",
            "2 JOB_ATTEMPT_PURPOSE_LEFT_VARIANT");
    assertThat(UpdateViewerStatusCommand.getDescriptor().getFields())
        .extracting(
            FieldDescriptor::getName,
            FieldDescriptor::getNumber,
            field -> field.getMessageType().getFullName())
        .containsExactly(
            tuple("target", 1, WorkerIdentity.getDescriptor().getFullName()),
            tuple("job_attempt_id", 2, Uuid.getDescriptor().getFullName()),
            tuple("viewer_status", 3, viewerStatus.getFullName()));
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when earlier messages"
          + " carry the viewer's status and made room")
  void shouldKeepFieldNumbersAndTypesThatWorkersBuildAgainstWhenEarlierMessagesCarryViewerStatus() {
    assertThat(
            List.of(
                field(EstablishWorkerSessionResponse.getDescriptor(), "update_viewer_status"),
                field(StartVariantCommand.getDescriptor(), "viewer_status"),
                field(StartVariantCommand.getDescriptor(), "preemption_policy"),
                field(WorkerSessionAccepted.getDescriptor(), "sends_viewer_status"),
                field(WorkerCapabilities.getDescriptor(), "chooses_pauses_and_makes_room"),
                field(JobAttemptStopped.getDescriptor(), "reason")))
        .extracting(
            FieldDescriptor::getNumber,
            FieldDescriptor::getType,
            ViewerStatusWorkerContractTest::oneofName)
        .containsExactly(
            tuple(10, Type.MESSAGE, "command"),
            tuple(3, Type.MESSAGE, ""),
            tuple(4, Type.ENUM, ""),
            tuple(16, Type.BOOL, ""),
            tuple(11, Type.BOOL, ""),
            tuple(2, Type.ENUM, ""));
    assertThat(values(PreemptionPolicy.getDescriptor()))
        .containsExactly(
            "0 PREEMPTION_POLICY_UNSPECIFIED",
            "1 PREEMPTION_POLICY_NEVER",
            "2 PREEMPTION_POLICY_LEFT_VARIANT");
    assertThat(values(JobAttemptStopReason.getDescriptor()))
        .containsExactly(
            "0 JOB_ATTEMPT_STOP_REASON_UNSPECIFIED", "1 JOB_ATTEMPT_STOP_REASON_MADE_ROOM");
  }

  private static ViewerStatus received(ViewerStatus sent) throws Exception {
    return ViewerStatus.parseFrom(sent.toByteArray());
  }

  private static FieldDescriptor field(Descriptor message, String name) {
    return message.findFieldByName(name);
  }

  private static String oneofName(FieldDescriptor field) {
    var oneof = field.getRealContainingOneof();
    return oneof == null ? "" : oneof.getName();
  }

  private static List<String> values(EnumDescriptor type) {
    return type.getValues().stream()
        .map((EnumValueDescriptor value) -> value.getNumber() + " " + value.getName())
        .toList();
  }

  private static Uuid uuid(UUID value) {
    return Uuid.newBuilder()
        .setMostSignificantBits(value.getMostSignificantBits())
        .setLeastSignificantBits(value.getLeastSignificantBits())
        .build();
  }
}
