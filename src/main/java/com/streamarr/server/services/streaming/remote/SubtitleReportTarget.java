package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.subtitle.SubtitleExtractionTrack;
import com.streamarr.server.services.streaming.remote.subtitle.SubtitleReportSessions;
import com.streamarr.server.services.subtitle.SubtitleAttemptFile;
import com.streamarr.server.services.subtitle.SubtitleAttemptFolder;
import com.streamarr.server.services.subtitle.SubtitleDocumentStore;
import java.io.OutputStream;
import java.util.List;

/**
 * Where a subtitle extraction attempt's report goes: the attempt's tracks, in the request's order,
 * and the store and folder that take its documents and fonts.
 */
record SubtitleReportTarget(
    List<SubtitleExtractionTrack> tracks, SubtitleDocumentStore store, SubtitleAttemptFolder folder)
    implements SubtitleReportSessions.Target {

  /** Creates the file in the attempt's folder. The caller closes the stream. */
  @Override
  public OutputStream create(SubtitleAttemptFile file) {
    return store.create(folder, file);
  }
}
