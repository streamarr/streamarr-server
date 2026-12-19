package com.streamarr.server.fixtures;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.streamarr.server.fakes.FakeImageRepository;
import com.streamarr.server.fakes.FakeItemResultRepository;
import com.streamarr.server.properties.ImageProperties;
import com.streamarr.server.services.artwork.ImageService;
import com.streamarr.server.services.metadata.ImageVariantService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

public final class ImageServiceFixture {

  private ImageServiceFixture() {}

  /**
   * An image service over empty fakes and an in-memory file system, storing under /data/images,
   * whose events reach no listener and whose meters go to a registry of its own.
   */
  public static ImageService.ImageServiceBuilder imageServiceBuilder() {
    return ImageService.builder()
        .imageRepository(new FakeImageRepository())
        .imageVariantService(new ImageVariantService())
        .imageProperties(new ImageProperties("/data/images"))
        .fileSystem(Jimfs.newFileSystem(Configuration.unix()))
        .itemResults(new FakeItemResultRepository())
        .events(_ -> {})
        .meterRegistry(new SimpleMeterRegistry());
  }
}
