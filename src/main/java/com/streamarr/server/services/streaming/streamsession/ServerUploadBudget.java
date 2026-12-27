package com.streamarr.server.services.streaming.streamsession;

import com.streamarr.server.domain.streaming.NetworkRoute;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.properties.StreamingProperties;
import com.streamarr.server.services.serversettings.ServerSettingsService;
import com.streamarr.server.services.serversettings.UploadBudgetSetting;
import com.streamarr.server.services.streaming.RuntimeStreamSessionRegistry;
import com.streamarr.server.services.streaming.playlist.UploadBudget;
import com.streamarr.server.services.streaming.playlist.VariantBandwidth;
import com.streamarr.server.services.streaming.streamcopy.CopyMediaPlaylist;
import com.streamarr.server.services.streaming.streamcopy.VideoCopyBandwidth;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.Builder;
import lombok.NonNull;
import org.springframework.stereotype.Service;

/**
 * The upload budget that every server instance shares (ADR 0104, ADR 0120). Its meters cover the
 * stream sessions of this instance alone, read no server settings and carry no tag for a viewer.
 */
@Service
public class ServerUploadBudget implements UploadBudget {

  private static final String ACTIVE_STREAMS = "streamarr.streaming.active_streams";

  private final ServerSettingsService serverSettings;
  private final RuntimeStreamSessionRegistry runtimeRegistry;
  private final ProducerLifecycleService producerLifecycle;
  private final OtherServerInstancesStreams otherInstances;
  private final StreamingProperties properties;
  private final Counter withheldVariants;

  @Builder
  ServerUploadBudget(
      @NonNull ServerSettingsService serverSettings,
      @NonNull RuntimeStreamSessionRegistry runtimeRegistry,
      @NonNull ProducerLifecycleService producerLifecycle,
      @NonNull OtherServerInstancesStreams otherInstances,
      @NonNull StreamingProperties properties,
      @NonNull MeterRegistry meterRegistry) {
    this.serverSettings = serverSettings;
    this.runtimeRegistry = runtimeRegistry;
    this.producerLifecycle = producerLifecycle;
    this.otherInstances = otherInstances;
    this.properties = properties;
    withheldVariants =
        Counter.builder("streamarr.streaming.upload_budget_withheld_variants")
            .description("Variants that the upload budget left out of served playlists")
            .register(meterRegistry);
    registerGauges(meterRegistry);
  }

  private void registerGauges(MeterRegistry meterRegistry) {
    Gauge.builder(
            "streamarr.streaming.internet_streams_bitrate",
            this,
            ServerUploadBudget::internetStreamsBitrate)
        .description(
            "The total average bitrate of the active stream sessions whose client reached the"
                + " server over the internet")
        .baseUnit("bits_per_second")
        .register(meterRegistry);
    for (var route : NetworkRoute.values()) {
      Gauge.builder(ACTIVE_STREAMS, this, budget -> budget.activeStreams(route).count())
          .description("Active stream sessions, by the network route that their client attested")
          .tag("network_route", route.name().toLowerCase(Locale.ROOT))
          .register(meterRegistry);
    }
  }

  /**
   * Counts each variant that it leaves out, once per served playlist. When it leaves out the
   * first-listed variant and no variant that stays runs or can start, the playlist stays whole.
   */
  @Override
  public Set<String> withholdFromPlaylist(StreamSession session) {
    var firstListed = VariantMedia.firstListed(session);
    var withheld = variantsWithheldFrom(session);
    if (withheld.contains(firstListed)
        && !producerLifecycle.startTopListedVariantUnlessOneRuns(
            session, keptVariants(session, withheld))) {
      withheld = Set.of();
    }

    if (!withheld.contains(firstListed)) {
      producerLifecycle.endPlaylistPlaceOnceUnused(session.getRegistration());
    }

    withheldVariants.increment(withheld.size());
    return withheld;
  }

  // The variants that stay, in the order that the playlist lists them. The lowest variant always
  // stays, so one stays when the first-listed variant is left out.
  private List<String> keptVariants(StreamSession session, Set<String> withheld) {
    return listedVariantAverages(session).keySet().stream()
        .filter(variant -> !withheld.contains(variant))
        .toList();
  }

  @Override
  public String topKeptVariant(StreamSession session) {
    return keptVariants(session, variantsOverTheShare(session)).getFirst();
  }

  @Override
  public Optional<UploadBudgetCause> exceededBy(StreamSession session) {
    var setting = serverSettings.uploadBudget();
    var remaining = remainingShare(setting, session);
    if (remaining.isEmpty()
        || average(session, VariantMedia.firstListed(session)) <= remaining.getAsLong()) {
      return Optional.empty();
    }

    return setting.internetUploadMegabitsPerSecond().map(UploadBudgetCause::new);
  }

  @Override
  public boolean countsLess(StreamSession encode, StreamSession copy) {
    return average(encode, topKeptVariant(encode)) < average(copy, VariantMedia.firstListed(copy));
  }

  @Override
  public UploadBudgetUse useOf(StreamSession session) {
    return useOf(session, isOn());
  }

  @Override
  public OptionalLong countedBitrate(UUID playbackSessionId) {
    return activeStreams(NetworkRoute.INTERNET)
        .filter(session -> session.getPlaybackSessionId().equals(playbackSessionId))
        .mapToLong(this::requestedAverage)
        .max();
  }

  // While no variant that stays runs or can start, the playlist stays whole. A copy with an unknown
  // bitrate counts at its audio alone and always stays, so it does not keep the playlist short.
  private Set<String> variantsWithheldFrom(StreamSession session) {
    var overTheShare = variantsOverTheShare(session);
    if (overTheShare.isEmpty()) {
      return overTheShare;
    }

    var anyPlayable =
        keptVariants(session, overTheShare).stream()
            .filter(variant -> !isACopyWithAnUnknownBitrate(session, variant))
            .anyMatch(variant -> producerLifecycle.isPlayable(session, variant));
    return anyPlayable ? overTheShare : Set.of();
  }

  // The lowest variant always stays, so the budget never leaves out a copy without encoded lower
  // variants.
  private Set<String> variantsOverTheShare(StreamSession session) {
    var remaining = remainingShare(serverSettings.uploadBudget(), session);
    if (remaining.isEmpty()) {
      return Set.of();
    }

    var averages = listedVariantAverages(session);
    var overTheShare =
        averages.entrySet().stream()
            .filter(variant -> variant.getValue() > remaining.getAsLong())
            .map(Map.Entry::getKey)
            .collect(Collectors.toSet());
    if (overTheShare.size() == averages.size()) {
      var lowest =
          averages.entrySet().stream().min(Map.Entry.comparingByValue()).orElseThrow().getKey();
      overTheShare.remove(lowest);
    }

    return overTheShare;
  }

  // The streams' share less what the other playback sessions count. Empty while the budget is off,
  // and for a stream session that does not count against it.
  private OptionalLong remainingShare(UploadBudgetSetting setting, StreamSession session) {
    var share = setting.streamShareBitsPerSecond();
    if (share.isEmpty() || useOf(session, true) != UploadBudgetUse.COUNTED) {
      return OptionalLong.empty();
    }

    return OptionalLong.of(share.getAsLong() - countedBeside(session));
  }

  // In the order that the playlist lists the variants.
  private Map<String, Long> listedVariantAverages(StreamSession session) {
    var averages = new LinkedHashMap<String, Long>();
    if (session.listsDefaultVariant()) {
      averages.put(
          StreamSession.defaultVariant(), average(session, StreamSession.defaultVariant()));
    }

    session
        .getVariants()
        .forEach(variant -> averages.put(variant.label(), average(session, variant.label())));
    return averages;
  }

  // Each other playback session counts once against a budget that is on, at the highest average
  // bitrate that a player requests from one of its counted stream sessions (ADR 0104). One that
  // counts here counts as it plays here, whatever another snapshot still says.
  private long countedBeside(StreamSession session) {
    var countedHere =
        runtimeRegistry.findAll().stream()
            .filter(held -> useOf(held, true) == UploadBudgetUse.COUNTED)
            .collect(
                Collectors.toMap(
                    StreamSession::getPlaybackSessionId, this::requestedAverage, Long::max));
    var averages = new HashMap<>(otherInstances.countedBitrates());
    averages.putAll(countedHere);
    averages.remove(session.getPlaybackSessionId());
    // The average of a damaged file can reach the largest long. A sum of doubles stays there too.
    return (long) averages.values().stream().mapToDouble(Long::doubleValue).sum();
  }

  private double internetStreamsBitrate() {
    return activeStreams(NetworkRoute.INTERNET).mapToDouble(this::requestedAverage).sum();
  }

  private Stream<StreamSession> activeStreams(NetworkRoute route) {
    return runtimeRegistry.findAll().stream()
        .filter(session -> !session.waitsForItsPlayer())
        .filter(session -> session.getNetworkRoute() == route);
  }

  // The attested route comes first, because it keeps the stream session out whether or not the
  // budget is on.
  private static UploadBudgetUse useOf(StreamSession session, boolean budgetOn) {
    if (session.getNetworkRoute() == NetworkRoute.LOCAL_NETWORK) {
      return UploadBudgetUse.LOCAL_NETWORK_ATTESTED;
    }

    if (!budgetOn) {
      return UploadBudgetUse.BUDGET_OFF;
    }

    if (session.waitsForItsPlayer()) {
      return UploadBudgetUse.SUSPENDED;
    }

    return UploadBudgetUse.COUNTED;
  }

  private boolean isOn() {
    return serverSettings.uploadBudget().streamShareBitsPerSecond().isPresent();
  }

  private long requestedAverage(StreamSession session) {
    return average(session, producerLifecycle.requestedVariant(session));
  }

  // Beside lower variants, the default variant is the copy.
  private boolean isACopyWithAnUnknownBitrate(StreamSession session, String variantLabel) {
    var probe = session.getMediaProbe();
    return variantLabel.equals(StreamSession.defaultVariant())
        && !VideoCopyBandwidth.isKnown(probe, CopyMediaPlaylist.of(probe, properties));
  }

  private long average(StreamSession session, String variantLabel) {
    return VariantBandwidth.averageOf(session, variantLabel, properties);
  }
}
