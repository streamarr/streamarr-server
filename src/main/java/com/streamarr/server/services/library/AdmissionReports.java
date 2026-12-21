package com.streamarr.server.services.library;

import com.streamarr.server.domain.media.ItemFailureReason;
import com.streamarr.server.domain.media.ItemOutcome;
import com.streamarr.server.domain.media.MatchingFailure;
import com.streamarr.server.services.concurrency.AdmittedTaskReport;

/**
 * What a finished file or title task reports to the adaptive limit (ADR 0041): its latency after
 * real processing, ignored without it, since that latency says nothing about capacity, and a drop
 * after a temporary provider failure.
 */
final class AdmissionReports {

  private AdmissionReports() {}

  static AdmittedTaskReport forMatching(MatchingOutcome outcome) {
    return switch (outcome) {
      case MatchingOutcome.Matched _ -> AdmittedTaskReport.LATENCY;
      case MatchingOutcome.CheckedSeason(var result) -> forRefresh(result);
      case MatchingOutcome.Skipped _ -> AdmittedTaskReport.IGNORED;
      case MatchingOutcome.NotMatched(var failure) -> forMatchingFailure(failure);
    };
  }

  static AdmittedTaskReport forRefresh(ItemOutcome outcome) {
    return switch (outcome) {
      case ItemOutcome.Succeeded _, ItemOutcome.Unavailable _ -> AdmittedTaskReport.LATENCY;
      case ItemOutcome.Failed(var reason, var _) -> forFailureReason(reason);
    };
  }

  private static AdmittedTaskReport forMatchingFailure(MatchingFailure failure) {
    return switch (failure.status()) {
      // A file whose name could not be parsed never reached the metadata provider.
      case METADATA_PARSING_FAILED -> AdmittedTaskReport.IGNORED;
      case METADATA_NOT_FOUND, EPISODE_NOT_LISTED -> AdmittedTaskReport.LATENCY;
      case METADATA_UNAVAILABLE, ENRICHMENT_FAILED -> forFailureReason(failure.reason());
      case UNMATCHED, MATCHED ->
          throw new IllegalStateException("A matching failure cannot end in " + failure.status());
    };
  }

  private static AdmittedTaskReport forFailureReason(ItemFailureReason reason) {
    return switch (reason) {
      case TEMPORARY -> AdmittedTaskReport.DROP;
      case MISCONFIGURED -> AdmittedTaskReport.IGNORED;
      case DOWNLOAD_FAILED, INVALID_MEDIA, SOURCE_INACCESSIBLE -> AdmittedTaskReport.LATENCY;
    };
  }
}
