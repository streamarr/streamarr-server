package com.streamarr.server.services.subtitle;

import com.streamarr.server.domain.task.SubtitleExtractionPriority;
import com.streamarr.server.domain.task.SubtitleExtractionTaskRequest;
import com.streamarr.server.repositories.media.SubtitleExtractionRepository;
import java.util.UUID;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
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
  private final SubtitleExtractionRequests requests;

  /**
   * Call it outside a transaction, as {@link SubtitleExtractionRequests} requires. Returns whether
   * the media file needs an extraction, which is then requested, or was already.
   */
  public boolean requestIfNeeded(
      UUID mediaFileId, String filepathUri, SubtitleExtractionPriority priority) {
    var current = inputs.inputsOf(mediaFileId);
    if (current.isEmpty() || extractions.holdsExtractionOf(mediaFileId, current.get())) {
      return false;
    }

    requests.request(
        SubtitleExtractionTaskRequest.builder()
            .mediaFileId(mediaFileId)
            .filepathUri(filepathUri)
            .snapshot(current.get().snapshot())
            .build(),
        priority);
    return true;
  }
}
