package com.streamarr.server.transcode.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumDescriptor;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor.Type;
import com.google.protobuf.Duration;
import com.streamarr.transcode.v1.DescribeJobAttemptCommand;
import com.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import com.streamarr.transcode.v1.JobAttemptDescription;
import com.streamarr.transcode.v1.JobAttemptDescription.ViewerPositionCase;
import com.streamarr.transcode.v1.JobAttemptPurpose;
import com.streamarr.transcode.v1.JobAttemptStopReason;
import com.streamarr.transcode.v1.JobAttemptStopped;
import com.streamarr.transcode.v1.StartVariantCommand;
import com.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.v1.WorkerCapabilities;
import com.streamarr.transcode.v1.WorkerIdentity;
import com.streamarr.transcode.v1.WorkerSessionAccepted;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Job Attempt Description Worker Contract Tests")
class JobAttemptDescriptionWorkerContractTest {

  @Test
  @DisplayName(
      "Should carry the purpose, the waiting seek, the position and the revision when the server"
          + " describes a job attempt again")
  void shouldCarryPurposeSeekPositionAndRevisionWhenServerDescribesJobAttemptAgain()
      throws Exception {
    var jobAttemptId = uuid(UUID.randomUUID());
    var description =
        JobAttemptDescription.newBuilder()
            .setRevision(7)
            .setPurpose(JobAttemptPurpose.JOB_ATTEMPT_PURPOSE_LEFT_VARIANT)
            .setSeekWaitsForFirstMediaSegment(true)
            .setAdvancingMediaTime(Duration.newBuilder().setSeconds(1_203).setNanos(5_000_000))
            .setRequestedVariantRuns(true)
            .build();
    var command =
        EstablishWorkerSessionResponse.newBuilder()
            .setDescribeJobAttempt(
                DescribeJobAttemptCommand.newBuilder()
                    .setTarget(workerIdentity())
                    .setJobAttemptId(jobAttemptId)
                    .setDescription(description))
            .build();

    var parsed = EstablishWorkerSessionResponse.parseFrom(command.toByteArray());

    assertThat(parsed.getDescribeJobAttempt().getTarget()).isEqualTo(workerIdentity());
    assertThat(parsed.getDescribeJobAttempt().getJobAttemptId()).isEqualTo(jobAttemptId);
    assertThat(parsed.getDescribeJobAttempt().getDescription()).isEqualTo(description);
  }

  @Test
  @DisplayName(
      "Should tell a viewer at the start of the media apart from an unknown position when the"
          + " server describes a job attempt")
  void shouldTellViewerAtStartOfMediaApartFromUnknownPositionWhenServerDescribesJobAttempt()
      throws Exception {
    var atTheStart = Duration.getDefaultInstance();
    var advancing = JobAttemptDescription.newBuilder().setAdvancingMediaTime(atTheStart).build();
    var standing = JobAttemptDescription.newBuilder().setStandingMediaTime(atTheStart).build();
    var unknown = JobAttemptDescription.getDefaultInstance();

    assertThat(List.of(received(advancing), received(standing), received(unknown)))
        .extracting(JobAttemptDescription::getViewerPositionCase)
        .containsExactly(
            ViewerPositionCase.ADVANCING_MEDIA_TIME,
            ViewerPositionCase.STANDING_MEDIA_TIME,
            ViewerPositionCase.VIEWERPOSITION_NOT_SET);
  }

  @Test
  @DisplayName(
      "Should describe nothing and allow no stop of a left variant when a server that does not"
          + " describe job attempts starts one")
  void shouldDescribeNothingAndAllowNoStopWhenServerWithoutDescriptionsStartsJobAttempt()
      throws Exception {
    var earlier = StartVariantCommand.newBuilder().setJob(VariantJob.getDefaultInstance()).build();

    var parsed = StartVariantCommand.parseFrom(earlier.toByteArray());

    assertThat(parsed.hasDescription()).isFalse();
    assertThat(parsed.getDescription().getRequestedVariantRuns()).isFalse();
    assertThat(parsed.getMayStopLeftVariant()).isFalse();
    assertThat(WorkerSessionAccepted.getDefaultInstance().getDescribesJobAttempts()).isFalse();
  }

  @Test
  @DisplayName(
      "Should claim no choice of pauses and no made room when a worker that does not use"
          + " descriptions registers and reports a stop")
  void shouldClaimNoChoiceOfPausesAndNoMadeRoomWhenWorkerWithoutDescriptionsReportsStop()
      throws Exception {
    var earlier = JobAttemptStopped.newBuilder().setJobAttemptId(uuid(UUID.randomUUID())).build();

    assertThat(JobAttemptStopped.parseFrom(earlier.toByteArray()).getReason())
        .isEqualTo(JobAttemptStopReason.JOB_ATTEMPT_STOP_REASON_UNSPECIFIED);
    assertThat(WorkerCapabilities.getDefaultInstance().getChoosesPausesAndMakesRoom()).isFalse();
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when publishing the"
          + " description of a job attempt")
  void shouldKeepFieldNumbersAndTypesThatWorkersBuildAgainstWhenPublishingDescription() {
    var description = JobAttemptDescription.getDescriptor();

    assertThat(description.getFields())
        .extracting(
            FieldDescriptor::getName,
            FieldDescriptor::getNumber,
            FieldDescriptor::getType,
            JobAttemptDescriptionWorkerContractTest::oneofName)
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
    assertThat(DescribeJobAttemptCommand.getDescriptor().getFields())
        .extracting(
            FieldDescriptor::getName,
            FieldDescriptor::getNumber,
            field -> field.getMessageType().getFullName())
        .containsExactly(
            tuple("target", 1, WorkerIdentity.getDescriptor().getFullName()),
            tuple("job_attempt_id", 2, Uuid.getDescriptor().getFullName()),
            tuple("description", 3, description.getFullName()));
  }

  @Test
  @DisplayName(
      "Should keep the field numbers and types that workers build against when earlier messages"
          + " carry descriptions and made room")
  void shouldKeepFieldNumbersAndTypesThatWorkersBuildAgainstWhenEarlierMessagesCarryDescriptions() {
    assertThat(
            List.of(
                field(EstablishWorkerSessionResponse.getDescriptor(), "describe_job_attempt"),
                field(StartVariantCommand.getDescriptor(), "description"),
                field(StartVariantCommand.getDescriptor(), "may_stop_left_variant"),
                field(WorkerSessionAccepted.getDescriptor(), "describes_job_attempts"),
                field(WorkerCapabilities.getDescriptor(), "chooses_pauses_and_makes_room"),
                field(JobAttemptStopped.getDescriptor(), "reason")))
        .extracting(
            FieldDescriptor::getNumber,
            FieldDescriptor::getType,
            JobAttemptDescriptionWorkerContractTest::oneofName)
        .containsExactly(
            tuple(10, Type.MESSAGE, "command"),
            tuple(3, Type.MESSAGE, ""),
            tuple(4, Type.BOOL, ""),
            tuple(16, Type.BOOL, ""),
            tuple(11, Type.BOOL, ""),
            tuple(2, Type.ENUM, ""));
    assertThat(values(JobAttemptStopReason.getDescriptor()))
        .containsExactly(
            "0 JOB_ATTEMPT_STOP_REASON_UNSPECIFIED", "1 JOB_ATTEMPT_STOP_REASON_MADE_ROOM");
  }

  private static JobAttemptDescription received(JobAttemptDescription sent) throws Exception {
    return JobAttemptDescription.parseFrom(sent.toByteArray());
  }

  private static FieldDescriptor field(Descriptor message, String name) {
    return message.findFieldByName(name);
  }

  private static String oneofName(FieldDescriptor field) {
    var oneof = field.getRealContainingOneof();
    return oneof == null ? "" : oneof.getName();
  }

  private static List<String> values(EnumDescriptor described) {
    return described.getValues().stream()
        .map((EnumValueDescriptor value) -> value.getNumber() + " " + value.getName())
        .toList();
  }

  private static WorkerIdentity workerIdentity() {
    return WorkerIdentity.newBuilder()
        .setWorkerId(uuid(UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa")))
        .setBootId(uuid(UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb")))
        .build();
  }

  private static Uuid uuid(UUID value) {
    return Uuid.newBuilder()
        .setMostSignificantBits(value.getMostSignificantBits())
        .setLeastSignificantBits(value.getLeastSignificantBits())
        .build();
  }
}
