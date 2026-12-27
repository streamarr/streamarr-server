package com.streamarr.server.services.serversettings;

import com.streamarr.server.domain.ServerSettings;
import com.streamarr.server.domain.streaming.EncoderPreset;
import com.streamarr.server.domain.streaming.EncoderPresetChoice;
import com.streamarr.server.exceptions.ServerSettingsMissingException;
import com.streamarr.server.repositories.ServerSettingsRepository;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.auth.InvitationLifetime;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.authorization.Intent;
import com.streamarr.server.services.events.serversettings.ServerSettingChangedEvent;
import com.streamarr.server.services.mutation.Outcome;
import java.time.Duration;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class ServerSettingsService implements InvitationLifetime {

  private final AuthorizationService authorizationService;
  private final ServerSettingsRepository serverSettingsRepository;
  private final ApplicationEventPublisher eventPublisher;

  public EncoderPresetSetting readEncoderPresetSetting(@NonNull AuthenticatedIdentity identity) {
    authorizationService.requireAllowed(identity, new Intent.ViewEncoderPreset());
    return EncoderPresetSetting.of(storedSettings().getEncoderPreset());
  }

  /** Last write wins; the audit columns record the ServerAdmin who made the change. */
  @Transactional
  public Outcome<EncoderPresetSetting, ChangeEncoderPresetRejection> changeEncoderPreset(
      @NonNull AuthenticatedIdentity identity, @NonNull String preset) {
    authorizationService.requireAllowed(identity, new Intent.ChangeEncoderPreset());
    var choice = EncoderPresetChoice.named(preset);
    if (choice.isEmpty()) {
      return Outcome.rejected(new ChangeEncoderPresetRejection.UnknownPreset());
    }

    var settings = storedSettings();
    settings.setEncoderPreset(choice.get());
    serverSettingsRepository.save(settings);
    return Outcome.accepted(EncoderPresetSetting.of(choice.get()));
  }

  /**
   * The preset that the variants of a new stream session in this video codec family run. The stream
   * session reads the setting for the system, not for a caller, so this read is not authorized.
   */
  public EncoderPreset resolveEncoderPreset(@NonNull String videoCodecFamily) {
    return storedSettings().getEncoderPreset().resolveFor(videoCodecFamily);
  }

  public IdleSegmentRetentionSetting readIdleSegmentRetentionSetting(
      @NonNull AuthenticatedIdentity identity) {
    authorizationService.requireAllowed(identity, new Intent.ViewIdleSegmentRetention());
    return storedIdleSegmentRetention();
  }

  /** Last write wins; the audit columns record the ServerAdmin who made the change. */
  @Transactional
  public Outcome<IdleSegmentRetentionSetting, ChangeIdleSegmentRetentionRejection>
      changeIdleSegmentRetention(@NonNull AuthenticatedIdentity identity, int minutes) {
    authorizationService.requireAllowed(identity, new Intent.ChangeIdleSegmentRetention());
    if (!IdleSegmentRetentionSetting.allows(minutes)) {
      return Outcome.rejected(new ChangeIdleSegmentRetentionRejection.OutOfRange());
    }

    var settings = storedSettings();
    settings.setIdleSegmentRetentionMinutes(minutes);
    serverSettingsRepository.save(settings);
    return Outcome.accepted(idleSegmentRetentionOf(settings));
  }

  /**
   * How long the server keeps a stream session, and its segments, after the last request for it.
   * The session reaper and playback tokens read the setting for the system, not for a caller, so
   * this read is not authorized.
   */
  public Duration idleSegmentRetention() {
    return storedIdleSegmentRetention().duration();
  }

  public NotificationRetentionSetting readNotificationRetentionSetting(
      @NonNull AuthenticatedIdentity identity) {
    authorizationService.requireAllowed(identity, new Intent.ViewNotificationRetention());
    return notificationRetentionOf(storedSettings());
  }

  /** Last write wins; the audit columns record the ServerAdmin who made the change. */
  @Transactional
  public Outcome<NotificationRetentionSetting, ChangeNotificationRetentionRejection>
      changeNotificationRetention(@NonNull AuthenticatedIdentity identity, int days) {
    authorizationService.requireAllowed(identity, new Intent.ChangeNotificationRetention());
    if (!NotificationRetentionSetting.allows(days)) {
      return Outcome.rejected(new ChangeNotificationRetentionRejection.OutOfRange());
    }

    var settings = storedSettings();
    settings.setNotificationRetentionDays(days);
    serverSettingsRepository.save(settings);
    return Outcome.accepted(notificationRetentionOf(settings));
  }

  /**
   * How long the server keeps Notification history, the news that its recipient read and the
   * requests that resolved, after its latest event. The retention sweep reads the setting for the
   * system, not for a caller, so this read is not authorized.
   */
  public Duration notificationRetention() {
    return notificationRetentionOf(storedSettings()).duration();
  }

  private static NotificationRetentionSetting notificationRetentionOf(ServerSettings settings) {
    return new NotificationRetentionSetting(
        settings.getId(), settings.getNotificationRetentionDays());
  }

  public LifetimeSetting readShareCodeLifetimeSetting(@NonNull AuthenticatedIdentity identity) {
    authorizationService.requireAllowed(identity, new Intent.ViewShareCodeLifetime());
    return shareCodeLifetimeOf(storedSettings());
  }

  /** Last write wins; the audit columns record the ServerAdmin who made the change. */
  @Transactional
  public Outcome<LifetimeSetting, ChangeLifetimeRejection> changeShareCodeLifetime(
      @NonNull AuthenticatedIdentity identity, int hours) {
    authorizationService.requireAllowed(identity, new Intent.ChangeShareCodeLifetime());
    if (!LifetimeSetting.allows(hours)) {
      return Outcome.rejected(new ChangeLifetimeRejection.OutOfRange());
    }

    var settings = storedSettings();
    settings.setShareCodeLifetimeHours(hours);
    serverSettingsRepository.save(settings);
    return Outcome.accepted(shareCodeLifetimeOf(settings));
  }

  /**
   * How long a share code stays live after it is issued. Issuing reads the setting for the code,
   * not for a caller, so this read is not authorized.
   */
  public Duration shareCodeLifetime() {
    return shareCodeLifetimeOf(storedSettings()).duration();
  }

  public LifetimeSetting readInvitationLifetimeSetting(@NonNull AuthenticatedIdentity identity) {
    authorizationService.requireAllowed(identity, new Intent.ViewInvitationLifetime());
    return invitationLifetimeOf(storedSettings());
  }

  /** Last write wins; the audit columns record the ServerAdmin who made the change. */
  @Transactional
  public Outcome<LifetimeSetting, ChangeLifetimeRejection> changeInvitationLifetime(
      @NonNull AuthenticatedIdentity identity, int hours) {
    authorizationService.requireAllowed(identity, new Intent.ChangeInvitationLifetime());
    if (!LifetimeSetting.allows(hours)) {
      return Outcome.rejected(new ChangeLifetimeRejection.OutOfRange());
    }

    var settings = storedSettings();
    settings.setInvitationLifetimeHours(hours);
    serverSettingsRepository.save(settings);
    return Outcome.accepted(invitationLifetimeOf(settings));
  }

  /**
   * How long an Account invitation, a ProfileManager invitation, or a share request waits for its
   * answer. Issuing reads the setting for what it issues, not for a caller, so this read is not
   * authorized.
   */
  @Override
  public Duration invitationLifetime() {
    return invitationLifetimeOf(storedSettings()).duration();
  }

  private static LifetimeSetting invitationLifetimeOf(ServerSettings settings) {
    return new LifetimeSetting(settings.getId(), settings.getInvitationLifetimeHours());
  }

  public ShareCodeLimitSetting readShareCodeLimitSetting(@NonNull AuthenticatedIdentity identity) {
    authorizationService.requireAllowed(identity, new Intent.ViewShareCodeLimit());
    return shareCodeLimitOf(storedSettings());
  }

  /**
   * Last write wins; the audit columns record the ServerAdmin who made the change. A lower limit
   * ends no live code: it refuses the next issue.
   */
  @Transactional
  public Outcome<ShareCodeLimitSetting, ChangeShareCodeLimitRejection> changeShareCodeLimit(
      @NonNull AuthenticatedIdentity identity, int codes) {
    authorizationService.requireAllowed(identity, new Intent.ChangeShareCodeLimit());
    if (!ShareCodeLimitSetting.allows(codes)) {
      return Outcome.rejected(new ChangeShareCodeLimitRejection.OutOfRange());
    }

    var settings = storedSettings();
    settings.setShareCodeLimit(codes);
    serverSettingsRepository.save(settings);
    return Outcome.accepted(shareCodeLimitOf(settings));
  }

  /**
   * How many live share codes a Household may hold at once. Issuing reads the setting for the
   * Household, not for a caller, so this read is not authorized.
   */
  public int shareCodeLimit() {
    return storedSettings().getShareCodeLimit();
  }

  private static ShareCodeLimitSetting shareCodeLimitOf(ServerSettings settings) {
    return new ShareCodeLimitSetting(settings.getId(), settings.getShareCodeLimit());
  }

  private static LifetimeSetting shareCodeLifetimeOf(ServerSettings settings) {
    return new LifetimeSetting(settings.getId(), settings.getShareCodeLifetimeHours());
  }

  private IdleSegmentRetentionSetting storedIdleSegmentRetention() {
    return idleSegmentRetentionOf(storedSettings());
  }

  private static IdleSegmentRetentionSetting idleSegmentRetentionOf(ServerSettings settings) {
    return new IdleSegmentRetentionSetting(
        settings.getId(), settings.getIdleSegmentRetentionMinutes());
  }

  public UploadBudgetSetting readUploadBudgetSetting(@NonNull AuthenticatedIdentity identity) {
    authorizationService.requireAllowed(identity, new Intent.ViewUploadBudget());
    return storedUploadBudget();
  }

  /**
   * Turns the budget off when {@code internetUploadMegabitsPerSecond} is empty. Last write wins;
   * the audit columns record the ServerAdmin who made the change.
   */
  @Transactional
  public Outcome<UploadBudgetSetting, ChangeUploadBudgetRejection> changeUploadBudget(
      @NonNull AuthenticatedIdentity identity,
      @NonNull Optional<Integer> internetUploadMegabitsPerSecond) {
    authorizationService.requireAllowed(identity, new Intent.ChangeUploadBudget());
    if (!UploadBudgetSetting.allows(internetUploadMegabitsPerSecond)) {
      return Outcome.rejected(new ChangeUploadBudgetRejection.OutOfRange());
    }

    var settings = storedSettings();
    settings.setInternetUploadMegabitsPerSecond(internetUploadMegabitsPerSecond.orElse(null));
    serverSettingsRepository.save(settings);
    eventPublisher.publishEvent(
        new ServerSettingChangedEvent(ServerSettingChangedEvent.Setting.UPLOAD_BUDGET));
    return Outcome.accepted(uploadBudgetOf(settings));
  }

  /**
   * The upload budget as playlists and metrics read it for the system, not for a caller, so this
   * read is not authorized.
   */
  public UploadBudgetSetting uploadBudget() {
    return storedUploadBudget();
  }

  private UploadBudgetSetting storedUploadBudget() {
    return uploadBudgetOf(storedSettings());
  }

  private static UploadBudgetSetting uploadBudgetOf(ServerSettings settings) {
    return new UploadBudgetSetting(
        settings.getId(), Optional.ofNullable(settings.getInternetUploadMegabitsPerSecond()));
  }

  private ServerSettings storedSettings() {
    return serverSettingsRepository.findAll().stream()
        .findFirst()
        .orElseThrow(ServerSettingsMissingException::new);
  }
}
