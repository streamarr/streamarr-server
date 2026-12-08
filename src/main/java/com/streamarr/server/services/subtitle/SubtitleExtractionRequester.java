package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import com.streamarr.server.repositories.media.SubtitleExtractionScheduleRepository;
import com.streamarr.server.services.events.subtitle.ProbeOutcomeStoredEvent;
import java.util.UUID;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * Requests a media file's subtitle extraction when no stored extraction read the inputs of its
 * stored probe outcome: when it has none, or when its stored extraction read other inputs.
 */
@Service
@Builder
@RequiredArgsConstructor
public class SubtitleExtractionRequester {

  private final SubtitleExtractionInputsReader inputs;
  private final SubtitleExtractionRepository extractions;
  private final SubtitleExtractionScheduleRepository schedule;

  // Runs in the probe publication's transaction, not after its commit. A server that stops
  // between the two then never leaves a stored outcome without its extraction.
  @EventListener
  public void onProbeOutcomeStored(ProbeOutcomeStoredEvent event) {
    requestIfNeeded(event.mediaFileId(), event.filepathUri(), SubtitleExtractionPriority.PROBED);
  }

  /**
   * Joins the caller's transaction. Returns whether the media file needs an extraction, which is
   * then requested, or was already.
   */
  public boolean requestIfNeeded(
      UUID mediaFileId, String filepathUri, SubtitleExtractionPriority priority) {
    var current = inputs.inputsOf(mediaFileId);
    if (current.isEmpty() || extractions.holdsExtractionOf(mediaFileId, current.get())) {
      return false;
    }

    schedule.scheduleIfAbsent(
        SubtitleExtractionTaskRequest.builder()
            .mediaFileId(mediaFileId)
            .filepathUri(filepathUri)
            .snapshot(current.get().snapshot())
            .build(),
        priority);
    return true;
  }
}
