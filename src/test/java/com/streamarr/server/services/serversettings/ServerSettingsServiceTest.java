package com.streamarr.server.services.serversettings;

import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.accountScopedBuilder;
import static com.streamarr.server.support.OutcomeTestSupport.accepted;
import static com.streamarr.server.support.OutcomeTestSupport.rejectionOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.EncoderPresetChoice;
import com.streamarr.server.exceptions.ServerSettingsMissingException;
import com.streamarr.server.fakes.CapturingEventPublisher;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeServerSettingsRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.events.serversettings.ServerSettingChangedEvent;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.access.AccessDeniedException;

@Tag("UnitTest")
@DisplayName("Server Settings Service Tests")
class ServerSettingsServiceTest {

  private final AuthenticatedIdentity identity = accountScopedBuilder().build();
  private final FakeAuthorizationService authorizationService =
      new FakeAuthorizationService(identity);
  private final FakeServerSettingsRepository serverSettingsRepository =
      new FakeServerSettingsRepository();
  private final CapturingEventPublisher events = new CapturingEventPublisher();
  private final ServerSettingsService serverSettingsService =
      new ServerSettingsService(authorizationService, serverSettingsRepository, events);

  @Test
  @DisplayName("Should resolve Automatic per codec when no ServerAdmin has changed the setting")
  void shouldResolveAutomaticPerCodecWhenNoServerAdminHasChangedSetting() {
    var setting = serverSettingsService.readEncoderPresetSetting(identity);

    assertThat(setting.preset()).isEqualTo(EncoderPresetChoice.AUTOMATIC);
    assertThat(setting.automatic())
        .isEqualTo(
            new AutomaticEncoderPresets(
                EncoderPreset.FASTER, EncoderPreset.VERYFAST, EncoderPreset.FAST));
    assertThat(serverSettingsService.resolveEncoderPreset("h264")).isEqualTo(EncoderPreset.FASTER);
    assertThat(serverSettingsService.resolveEncoderPreset("hevc"))
        .isEqualTo(EncoderPreset.VERYFAST);
    assertThat(serverSettingsService.resolveEncoderPreset("av1")).isEqualTo(EncoderPreset.FAST);
    assertThat(authorizationService.recordedIntents())
        .containsExactly(new Intent.ViewEncoderPreset());
  }

  @Test
  @DisplayName("Should apply one fixed preset to every codec when a ServerAdmin sets it")
  void shouldApplyFixedPresetToEveryCodecWhenServerAdminSetsIt() {
    var setting = accepted(serverSettingsService.changeEncoderPreset(identity, "MEDIUM"));

    assertThat(setting.preset()).isEqualTo(EncoderPresetChoice.MEDIUM);
    assertThat(serverSettingsService.readEncoderPresetSetting(identity).preset())
        .isEqualTo(EncoderPresetChoice.MEDIUM);
    assertThat(serverSettingsService.resolveEncoderPreset("h264")).isEqualTo(EncoderPreset.MEDIUM);
    assertThat(serverSettingsService.resolveEncoderPreset("hevc")).isEqualTo(EncoderPreset.MEDIUM);
    assertThat(serverSettingsService.resolveEncoderPreset("av1")).isEqualTo(EncoderPreset.MEDIUM);
    assertThat(authorizationService.recordedIntents()).startsWith(new Intent.ChangeEncoderPreset());
  }

  @Test
  @DisplayName("Should keep reporting what Automatic uses when a fixed preset is set")
  void shouldKeepReportingAutomaticPresetsWhenFixedPresetIsSet() {
    var setting = accepted(serverSettingsService.changeEncoderPreset(identity, "SLOW"));

    assertThat(setting.automatic())
        .isEqualTo(
            new AutomaticEncoderPresets(
                EncoderPreset.FASTER, EncoderPreset.VERYFAST, EncoderPreset.FAST));
  }

  @Test
  @DisplayName("Should return to Automatic when a ServerAdmin chooses Automatic again")
  void shouldReturnToAutomaticWhenServerAdminChoosesAutomaticAgain() {
    accepted(serverSettingsService.changeEncoderPreset(identity, "VERYSLOW"));

    var setting = accepted(serverSettingsService.changeEncoderPreset(identity, "AUTOMATIC"));

    assertThat(setting.preset()).isEqualTo(EncoderPresetChoice.AUTOMATIC);
    assertThat(serverSettingsService.resolveEncoderPreset("hevc"))
        .isEqualTo(EncoderPreset.VERYFAST);
  }

  @Test
  @DisplayName("Should refuse the change when the caller is not a ServerAdmin")
  void shouldRefuseChangeWhenCallerIsNotServerAdmin() {
    authorizationService.denyAll();

    assertThatThrownBy(() -> serverSettingsService.changeEncoderPreset(identity, "MEDIUM"))
        .isInstanceOf(AccessDeniedException.class);

    assertThat(serverSettingsService.resolveEncoderPreset("h264")).isEqualTo(EncoderPreset.FASTER);
  }

  @Test
  @DisplayName("Should refuse the read when the caller is not a ServerAdmin")
  void shouldRefuseReadWhenCallerIsNotServerAdmin() {
    authorizationService.denyAll();

    assertThatThrownBy(() -> serverSettingsService.readEncoderPresetSetting(identity))
        .isInstanceOf(AccessDeniedException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "medium", "PLACEBO", "10", "ULTRAFAST"})
  @DisplayName("Should reject the change and keep the setting when the preset is not on the scale")
  void shouldRejectChangeAndKeepSettingWhenPresetIsNotOnScale(String preset) {
    var outcome = serverSettingsService.changeEncoderPreset(identity, preset);

    assertThat(rejectionOf(outcome)).isEqualTo(new ChangeEncoderPresetRejection.UnknownPreset());
    assertThat(serverSettingsService.resolveEncoderPreset("h264")).isEqualTo(EncoderPreset.FASTER);
  }

  @Test
  @DisplayName(
      "Should refuse a caller who is not a ServerAdmin when the preset name is also unknown")
  void shouldRefuseCallerWhoIsNotServerAdminWhenPresetNameIsAlsoUnknown() {
    authorizationService.denyAll();

    assertThatThrownBy(() -> serverSettingsService.changeEncoderPreset(identity, "PLACEBO"))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName("Should keep idle stream sessions for one hour when no ServerAdmin has changed it")
  void shouldKeepIdleStreamSessionsForOneHourWhenNoServerAdminHasChangedIt() {
    assertThat(serverSettingsService.idleSegmentRetention()).isEqualTo(Duration.ofHours(1));
  }

  @Test
  @DisplayName(
      "Should report one hour and the allowed range when a ServerAdmin reads the retention")
  void shouldReportOneHourAndAllowedRangeWhenServerAdminReadsRetention() {
    var setting = serverSettingsService.readIdleSegmentRetentionSetting(identity);

    assertThat(setting.minutes()).isEqualTo(60);
    assertThat(setting.minimumMinutes()).isEqualTo(5);
    assertThat(setting.maximumMinutes()).isEqualTo(10_080);
    assertThat(authorizationService.recordedIntents())
        .containsExactly(new Intent.ViewIdleSegmentRetention());
  }

  @ParameterizedTest
  @ValueSource(ints = {5, 30, 10_080})
  @DisplayName("Should keep idle stream sessions for the new time when a ServerAdmin changes it")
  void shouldKeepIdleStreamSessionsForNewTimeWhenServerAdminChangesIt(int minutes) {
    var setting = accepted(serverSettingsService.changeIdleSegmentRetention(identity, minutes));

    assertThat(setting.minutes()).isEqualTo(minutes);
    assertThat(serverSettingsService.readIdleSegmentRetentionSetting(identity).minutes())
        .isEqualTo(minutes);
    assertThat(serverSettingsService.idleSegmentRetention()).isEqualTo(Duration.ofMinutes(minutes));
    assertThat(authorizationService.recordedIntents())
        .startsWith(new Intent.ChangeIdleSegmentRetention());
  }

  @Test
  @DisplayName(
      "Should identify the setting by the stored settings id when a ServerAdmin reads and changes"
          + " the retention")
  void shouldIdentifySettingByStoredSettingsIdWhenServerAdminReadsAndChangesRetention() {
    var settingsId = serverSettingsRepository.findAll().getFirst().getId();

    var read = serverSettingsService.readIdleSegmentRetentionSetting(identity);
    var changed = accepted(serverSettingsService.changeIdleSegmentRetention(identity, 30));

    assertThat(settingsId).isNotNull();
    assertThat(read.id()).isEqualTo(settingsId);
    assertThat(changed.id()).isEqualTo(settingsId);
  }

  @ParameterizedTest
  @ValueSource(ints = {Integer.MIN_VALUE, -60, 0, 4, 10_081, Integer.MAX_VALUE})
  @DisplayName("Should reject the change and keep one hour when the retention is out of range")
  void shouldRejectChangeAndKeepOneHourWhenRetentionIsOutOfRange(int minutes) {
    var outcome = serverSettingsService.changeIdleSegmentRetention(identity, minutes);

    assertThat(rejectionOf(outcome))
        .isEqualTo(new ChangeIdleSegmentRetentionRejection.OutOfRange());
    assertThat(serverSettingsService.idleSegmentRetention()).isEqualTo(Duration.ofHours(1));
  }

  @ParameterizedTest
  @ValueSource(ints = {30, 4})
  @DisplayName(
      "Should refuse a caller who is not a ServerAdmin and keep one hour when the caller changes"
          + " the retention")
  void shouldRefuseCallerWhoIsNotServerAdminAndKeepOneHourWhenCallerChangesRetention(int minutes) {
    authorizationService.denyAll();

    assertThatThrownBy(() -> serverSettingsService.changeIdleSegmentRetention(identity, minutes))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(serverSettingsService.idleSegmentRetention()).isEqualTo(Duration.ofHours(1));
  }

  @Test
  @DisplayName("Should refuse the retention read when the caller is not a ServerAdmin")
  void shouldRefuseRetentionReadWhenCallerIsNotServerAdmin() {
    authorizationService.denyAll();

    assertThatThrownBy(() -> serverSettingsService.readIdleSegmentRetentionSetting(identity))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName(
      "Should keep Notification history for ninety days when no ServerAdmin has changed it")
  void shouldKeepNotificationHistoryForNinetyDaysWhenNoServerAdminHasChangedIt() {
    assertThat(serverSettingsService.notificationRetention()).isEqualTo(Duration.ofDays(90));
  }

  @Test
  @DisplayName("Should keep Notification history for the stored days when the setting was changed")
  void shouldKeepNotificationHistoryForTheStoredDaysWhenTheSettingWasChanged() {
    var settings = serverSettingsRepository.findAll().getFirst();
    settings.setNotificationRetentionDays(30);
    serverSettingsRepository.save(settings);

    assertThat(serverSettingsService.notificationRetention()).isEqualTo(Duration.ofDays(30));
  }

  @Test
  @DisplayName(
      "Should report ninety days and the allowed range when a ServerAdmin reads the Notification"
          + " retention")
  void shouldReportNinetyDaysAndTheAllowedRangeWhenAServerAdminReadsTheNotificationRetention() {
    var settingsId = serverSettingsRepository.findAll().getFirst().getId();

    var setting = serverSettingsService.readNotificationRetentionSetting(identity);

    assertThat(setting.id()).isEqualTo(settingsId);
    assertThat(setting.days()).isEqualTo(90);
    assertThat(setting.minimumDays()).isEqualTo(1);
    assertThat(setting.maximumDays()).isEqualTo(365);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 30, 365})
  @DisplayName(
      "Should keep Notification history for the new days when a ServerAdmin changes the retention")
  void shouldKeepNotificationHistoryForTheNewDaysWhenAServerAdminChangesTheRetention(int days) {
    var setting = accepted(serverSettingsService.changeNotificationRetention(identity, days));

    assertThat(setting.days()).isEqualTo(days);
    assertThat(setting.id()).isEqualTo(serverSettingsRepository.findAll().getFirst().getId());
    assertThat(serverSettingsService.notificationRetention()).isEqualTo(Duration.ofDays(days));
    assertThat(authorizationService.recordedIntents())
        .startsWith(new Intent.ChangeNotificationRetention());
  }

  @ParameterizedTest
  @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 366, Integer.MAX_VALUE})
  @DisplayName(
      "Should reject the change and keep ninety days when the Notification retention is out of"
          + " range")
  void shouldRejectTheChangeAndKeepNinetyDaysWhenTheNotificationRetentionIsOutOfRange(int days) {
    var outcome = serverSettingsService.changeNotificationRetention(identity, days);

    assertThat(rejectionOf(outcome))
        .isEqualTo(new ChangeNotificationRetentionRejection.OutOfRange());
    assertThat(serverSettingsService.notificationRetention()).isEqualTo(Duration.ofDays(90));
  }

  @ParameterizedTest
  @ValueSource(ints = {30, 0})
  @DisplayName(
      "Should refuse a caller who is not a ServerAdmin and keep ninety days when the caller"
          + " changes the Notification retention")
  void shouldRefuseACallerWhoIsNotAServerAdminWhenTheCallerChangesTheNotificationRetention(
      int days) {
    authorizationService.denyAll();

    assertThatThrownBy(() -> serverSettingsService.changeNotificationRetention(identity, days))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(serverSettingsService.notificationRetention()).isEqualTo(Duration.ofDays(90));
  }

  @Test
  @DisplayName("Should refuse the Notification retention read when the caller is not a ServerAdmin")
  void shouldRefuseTheNotificationRetentionReadWhenTheCallerIsNotAServerAdmin() {
    authorizationService.denyAll();

    assertThatThrownBy(() -> serverSettingsService.readNotificationRetentionSetting(identity))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName("Should let share codes last seven days when no ServerAdmin has changed it")
  void shouldLetShareCodesLastSevenDaysWhenNoServerAdminHasChangedIt() {
    assertThat(serverSettingsService.shareCodeLifetime()).isEqualTo(Duration.ofDays(7));
  }

  @Test
  @DisplayName("Should let share codes last the stored hours when the setting was changed")
  void shouldLetShareCodesLastTheStoredHoursWhenTheSettingWasChanged() {
    var settings = serverSettingsRepository.findAll().getFirst();
    settings.setShareCodeLifetimeHours(2);
    serverSettingsRepository.save(settings);

    assertThat(serverSettingsService.shareCodeLifetime()).isEqualTo(Duration.ofHours(2));
  }

  @Test
  @DisplayName(
      "Should report seven days and the allowed range when a ServerAdmin reads the share code"
          + " lifetime")
  void shouldReportSevenDaysAndTheAllowedRangeWhenAServerAdminReadsTheShareCodeLifetime() {
    var settingsId = serverSettingsRepository.findAll().getFirst().getId();

    var setting = serverSettingsService.readShareCodeLifetimeSetting(identity);

    assertThat(setting.id()).isEqualTo(settingsId);
    assertThat(setting.hours()).isEqualTo(168);
    assertThat(setting.minimumHours()).isEqualTo(1);
    assertThat(setting.maximumHours()).isEqualTo(720);
    assertThat(authorizationService.recordedIntents())
        .containsExactly(new Intent.ViewShareCodeLifetime());
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 24, 720})
  @DisplayName("Should let share codes last the new hours when a ServerAdmin changes the lifetime")
  void shouldLetShareCodesLastTheNewHoursWhenAServerAdminChangesTheLifetime(int hours) {
    var setting = accepted(serverSettingsService.changeShareCodeLifetime(identity, hours));

    assertThat(setting.hours()).isEqualTo(hours);
    assertThat(setting.id()).isEqualTo(serverSettingsRepository.findAll().getFirst().getId());
    assertThat(serverSettingsService.shareCodeLifetime()).isEqualTo(Duration.ofHours(hours));
    assertThat(authorizationService.recordedIntents())
        .startsWith(new Intent.ChangeShareCodeLifetime());
  }

  @ParameterizedTest
  @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 721, Integer.MAX_VALUE})
  @DisplayName(
      "Should reject the change and keep seven days when the share code lifetime is out of range")
  void shouldRejectTheChangeAndKeepSevenDaysWhenTheShareCodeLifetimeIsOutOfRange(int hours) {
    var outcome = serverSettingsService.changeShareCodeLifetime(identity, hours);

    assertThat(rejectionOf(outcome)).isEqualTo(new ChangeLifetimeRejection.OutOfRange());
    assertThat(serverSettingsService.shareCodeLifetime()).isEqualTo(Duration.ofDays(7));
  }

  @ParameterizedTest
  @ValueSource(ints = {24, 0})
  @DisplayName(
      "Should refuse a caller who is not a ServerAdmin and keep seven days when the caller changes"
          + " the share code lifetime")
  void
      shouldRefuseACallerWhoIsNotAServerAdminAndKeepSevenDaysWhenTheCallerChangesTheShareCodeLifetime(
          int hours) {
    authorizationService.denyAll();

    assertThatThrownBy(() -> serverSettingsService.changeShareCodeLifetime(identity, hours))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(serverSettingsService.shareCodeLifetime()).isEqualTo(Duration.ofDays(7));
  }

  @Test
  @DisplayName("Should refuse the share code lifetime read when the caller is not a ServerAdmin")
  void shouldRefuseTheShareCodeLifetimeReadWhenTheCallerIsNotAServerAdmin() {
    authorizationService.denyAll();

    assertThatThrownBy(() -> serverSettingsService.readShareCodeLifetimeSetting(identity))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName("Should let invitations last seven days when no ServerAdmin has changed it")
  void shouldLetInvitationsLastSevenDaysWhenNoServerAdminHasChangedIt() {
    assertThat(serverSettingsService.invitationLifetime()).isEqualTo(Duration.ofDays(7));
  }

  @Test
  @DisplayName("Should let invitations last the stored hours when the setting was changed")
  void shouldLetInvitationsLastTheStoredHoursWhenTheSettingWasChanged() {
    var settings = serverSettingsRepository.findAll().getFirst();
    settings.setInvitationLifetimeHours(2);
    serverSettingsRepository.save(settings);

    assertThat(serverSettingsService.invitationLifetime()).isEqualTo(Duration.ofHours(2));
  }

  @Test
  @DisplayName(
      "Should report seven days and the allowed range when a ServerAdmin reads the invitation"
          + " lifetime")
  void shouldReportSevenDaysAndTheAllowedRangeWhenAServerAdminReadsTheInvitationLifetime() {
    var settingsId = serverSettingsRepository.findAll().getFirst().getId();

    var setting = serverSettingsService.readInvitationLifetimeSetting(identity);

    assertThat(setting.id()).isEqualTo(settingsId);
    assertThat(setting.hours()).isEqualTo(168);
    assertThat(setting.minimumHours()).isEqualTo(1);
    assertThat(setting.maximumHours()).isEqualTo(720);
    assertThat(authorizationService.recordedIntents())
        .containsExactly(new Intent.ViewInvitationLifetime());
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 24, 720})
  @DisplayName("Should let invitations last the new hours when a ServerAdmin changes the lifetime")
  void shouldLetInvitationsLastTheNewHoursWhenAServerAdminChangesTheLifetime(int hours) {
    var setting = accepted(serverSettingsService.changeInvitationLifetime(identity, hours));

    assertThat(setting.hours()).isEqualTo(hours);
    assertThat(setting.id()).isEqualTo(serverSettingsRepository.findAll().getFirst().getId());
    assertThat(serverSettingsService.invitationLifetime()).isEqualTo(Duration.ofHours(hours));
    assertThat(serverSettingsService.shareCodeLifetime()).isEqualTo(Duration.ofDays(7));
    assertThat(authorizationService.recordedIntents())
        .startsWith(new Intent.ChangeInvitationLifetime());
  }

  @ParameterizedTest
  @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 721, Integer.MAX_VALUE})
  @DisplayName(
      "Should reject the change and keep seven days when the invitation lifetime is out of range")
  void shouldRejectTheChangeAndKeepSevenDaysWhenTheInvitationLifetimeIsOutOfRange(int hours) {
    var outcome = serverSettingsService.changeInvitationLifetime(identity, hours);

    assertThat(rejectionOf(outcome)).isEqualTo(new ChangeLifetimeRejection.OutOfRange());
    assertThat(serverSettingsService.invitationLifetime()).isEqualTo(Duration.ofDays(7));
  }

  @ParameterizedTest
  @ValueSource(ints = {24, 0})
  @DisplayName(
      "Should refuse a caller who is not a ServerAdmin and keep seven days when the caller changes"
          + " the invitation lifetime")
  void
      shouldRefuseACallerWhoIsNotAServerAdminAndKeepSevenDaysWhenTheCallerChangesTheInvitationLifetime(
          int hours) {
    authorizationService.denyAll();

    assertThatThrownBy(() -> serverSettingsService.changeInvitationLifetime(identity, hours))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(serverSettingsService.invitationLifetime()).isEqualTo(Duration.ofDays(7));
  }

  @Test
  @DisplayName("Should refuse the invitation lifetime read when the caller is not a ServerAdmin")
  void shouldRefuseTheInvitationLifetimeReadWhenTheCallerIsNotAServerAdmin() {
    authorizationService.denyAll();

    assertThatThrownBy(() -> serverSettingsService.readInvitationLifetimeSetting(identity))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName(
      "Should let a Household hold ten live share codes when no ServerAdmin has changed the limit")
  void shouldLetAHouseholdHoldTenLiveShareCodesWhenNoServerAdminHasChangedTheLimit() {
    assertThat(serverSettingsService.shareCodeLimit()).isEqualTo(10);
  }

  @Test
  @DisplayName(
      "Should report ten codes and the allowed range when a ServerAdmin reads the share code limit")
  void shouldReportTenCodesAndTheAllowedRangeWhenAServerAdminReadsTheShareCodeLimit() {
    var settingsId = serverSettingsRepository.findAll().getFirst().getId();

    var setting = serverSettingsService.readShareCodeLimitSetting(identity);

    assertThat(setting.id()).isEqualTo(settingsId);
    assertThat(setting.codes()).isEqualTo(10);
    assertThat(setting.minimumCodes()).isEqualTo(1);
    assertThat(setting.maximumCodes()).isEqualTo(100);
    assertThat(authorizationService.recordedIntents())
        .containsExactly(new Intent.ViewShareCodeLimit());
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 50, 100})
  @DisplayName(
      "Should let a Household hold the new number of live codes when a ServerAdmin changes the"
          + " limit")
  void shouldLetAHouseholdHoldTheNewNumberOfLiveCodesWhenAServerAdminChangesTheLimit(int codes) {
    var setting = accepted(serverSettingsService.changeShareCodeLimit(identity, codes));

    assertThat(setting.codes()).isEqualTo(codes);
    assertThat(setting.id()).isEqualTo(serverSettingsRepository.findAll().getFirst().getId());
    assertThat(serverSettingsService.shareCodeLimit()).isEqualTo(codes);
    assertThat(authorizationService.recordedIntents())
        .startsWith(new Intent.ChangeShareCodeLimit());
  }

  @ParameterizedTest
  @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 101, Integer.MAX_VALUE})
  @DisplayName(
      "Should reject the change and keep ten codes when the share code limit is out of range")
  void shouldRejectTheChangeAndKeepTenCodesWhenTheShareCodeLimitIsOutOfRange(int codes) {
    var outcome = serverSettingsService.changeShareCodeLimit(identity, codes);

    assertThat(rejectionOf(outcome)).isEqualTo(new ChangeShareCodeLimitRejection.OutOfRange());
    assertThat(serverSettingsService.shareCodeLimit()).isEqualTo(10);
  }

  @ParameterizedTest
  @ValueSource(ints = {5, 0})
  @DisplayName(
      "Should refuse a caller who is not a ServerAdmin and keep ten codes when the caller changes"
          + " the share code limit")
  void shouldRefuseACallerWhoIsNotAServerAdminAndKeepTenCodesWhenTheCallerChangesTheShareCodeLimit(
      int codes) {
    authorizationService.denyAll();

    assertThatThrownBy(() -> serverSettingsService.changeShareCodeLimit(identity, codes))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(serverSettingsService.shareCodeLimit()).isEqualTo(10);
  }

  @Test
  @DisplayName("Should refuse the share code limit read when the caller is not a ServerAdmin")
  void shouldRefuseTheShareCodeLimitReadWhenTheCallerIsNotAServerAdmin() {
    authorizationService.denyAll();

    assertThatThrownBy(() -> serverSettingsService.readShareCodeLimitSetting(identity))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test
  @DisplayName("Should keep the upload budget off when no ServerAdmin has set it")
  void shouldKeepTheUploadBudgetOffWhenNoServerAdminHasSetIt() {
    var setting = serverSettingsService.readUploadBudgetSetting(identity);

    assertThat(setting.internetUploadMegabitsPerSecond()).isEmpty();
    assertThat(setting.streamShareMegabitsPerSecond()).isEmpty();
    assertThat(setting.streamSharePercent()).isEqualTo(80);
    assertThat(setting.minimumInternetUploadMegabitsPerSecond()).isEqualTo(1);
    assertThat(setting.maximumInternetUploadMegabitsPerSecond()).isEqualTo(10_000);
    assertThat(serverSettingsService.uploadBudget().streamShareBitsPerSecond()).isEmpty();
    assertThat(authorizationService.recordedIntents())
        .containsExactly(new Intent.ViewUploadBudget());
  }

  @ParameterizedTest
  @CsvSource({"1, 0.8, 800000", "20, 16.0, 16000000", "10000, 8000.0, 8000000000"})
  @DisplayName(
      "Should store the internet upload speed and give streams 80% of it when a ServerAdmin sets"
          + " one within the range")
  void shouldStoreTheUploadSpeedAndGiveStreams80PercentWhenAServerAdminSetsOneWithinTheRange(
      int megabitsPerSecond, double streamShareMegabits, long streamShareBits) {
    var setting =
        accepted(
            serverSettingsService.changeUploadBudget(identity, Optional.of(megabitsPerSecond)));

    assertThat(setting.internetUploadMegabitsPerSecond()).contains(megabitsPerSecond);
    assertThat(setting.streamShareMegabitsPerSecond()).contains(streamShareMegabits);
    var stored = serverSettingsService.readUploadBudgetSetting(identity);
    assertThat(stored.internetUploadMegabitsPerSecond()).contains(megabitsPerSecond);
    assertThat(serverSettingsService.uploadBudget().streamShareBitsPerSecond())
        .hasValue(streamShareBits);
    assertThat(authorizationService.recordedIntents()).startsWith(new Intent.ChangeUploadBudget());
  }

  @Test
  @DisplayName(
      "Should identify the upload budget by the stored settings id when a ServerAdmin reads and"
          + " changes it")
  void shouldIdentifyTheUploadBudgetByTheStoredSettingsIdWhenAServerAdminReadsAndChangesIt() {
    var settingsId = serverSettingsRepository.findAll().getFirst().getId();

    var read = serverSettingsService.readUploadBudgetSetting(identity);
    var changed = accepted(serverSettingsService.changeUploadBudget(identity, Optional.of(20)));

    assertThat(settingsId).isNotNull();
    assertThat(read.id()).isEqualTo(settingsId);
    assertThat(changed.id()).isEqualTo(settingsId);
    assertThat(serverSettingsService.uploadBudget().id()).isEqualTo(settingsId);
  }

  @Test
  @DisplayName("Should turn the upload budget off when a ServerAdmin clears it")
  void shouldTurnTheUploadBudgetOffWhenAServerAdminClearsIt() {
    accepted(serverSettingsService.changeUploadBudget(identity, Optional.of(20)));

    var setting = accepted(serverSettingsService.changeUploadBudget(identity, Optional.empty()));

    assertThat(setting.internetUploadMegabitsPerSecond()).isEmpty();
    assertThat(serverSettingsService.uploadBudget().streamShareBitsPerSecond()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(ints = {Integer.MIN_VALUE, -1, 0, 10_001, Integer.MAX_VALUE})
  @DisplayName(
      "Should reject the upload speed and keep the budget off when it lies outside the range")
  void shouldRejectTheUploadSpeedAndKeepTheBudgetOffWhenItLiesOutsideTheRange(
      int megabitsPerSecond) {
    var outcome =
        serverSettingsService.changeUploadBudget(identity, Optional.of(megabitsPerSecond));

    assertThat(rejectionOf(outcome)).isEqualTo(new ChangeUploadBudgetRejection.OutOfRange());
    assertThat(serverSettingsService.uploadBudget().streamShareBitsPerSecond()).isEmpty();
    assertThat(events.getEventsOfType(Object.class)).isEmpty();
  }

  @Test
  @DisplayName("Should announce the change when a ServerAdmin saves the upload budget")
  void shouldAnnounceTheChangeWhenAServerAdminSavesTheUploadBudget() {
    accepted(serverSettingsService.changeUploadBudget(identity, Optional.of(20)));

    assertThat(events.getEventsOfType(ServerSettingChangedEvent.class))
        .containsExactly(
            new ServerSettingChangedEvent(ServerSettingChangedEvent.Setting.UPLOAD_BUDGET));
  }

  @Test
  @DisplayName(
      "Should refuse the caller before checking the upload speed's range when the caller is not a"
          + " ServerAdmin")
  void shouldRefuseBeforeCheckingTheUploadSpeedsRangeWhenTheCallerIsNotAServerAdmin() {
    authorizationService.denyAll();
    var outOfRange = Optional.of(0);

    assertThatThrownBy(() -> serverSettingsService.changeUploadBudget(identity, outOfRange))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> serverSettingsService.readUploadBudgetSetting(identity))
        .isInstanceOf(AccessDeniedException.class);
    assertThat(serverSettingsService.uploadBudget().streamShareBitsPerSecond()).isEmpty();
  }

  @Test
  @DisplayName("Should fail with a missing-settings error when the settings row is absent")
  void shouldFailWithMissingSettingsErrorWhenSettingsRowIsAbsent() {
    serverSettingsRepository.deleteAll();

    assertThatThrownBy(() -> serverSettingsService.resolveEncoderPreset("h264"))
        .isInstanceOf(ServerSettingsMissingException.class);
  }
}
