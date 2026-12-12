package com.streamarr.server.services.streaming.remote.variant;

import static com.streamarr.server.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;

import com.streamarr.server.domain.streaming.TranscodeRequest;
import com.streamarr.transcode.v1.VariantJob;
import java.nio.file.Path;

public final class PlannedVariantJobFixture {

  private PlannedVariantJobFixture() {}

  public static VariantJob jobFor(TranscodeRequest request) {
    return new RemoteVariantJobMapper(SOURCE_NAMESPACE_ID, Path.of("/media/movies")).map(request);
  }
}
