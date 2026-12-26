package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.TitleVisibilityFixture.everyTitleVisible;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.streamarr.server.fakes.FakeImageRepository;
import com.streamarr.server.fakes.FakeItemResultRepository;
import com.streamarr.server.properties.ImageProperties;
import com.streamarr.server.services.artwork.ArtworkResultsAnnouncer;
import com.streamarr.server.services.artwork.ImageService;
import com.streamarr.server.services.metadata.ImageVariantService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

public final class ImageServiceFixture {

  private ImageServiceFixture() {}

  /**
   * An image service over empty fakes and an in-memory file system, storing under /data/images,
   * whose events reach no listener, whose announcer counts failures in a registry of its own and
   * which shows every title.
   */
  public static ImageService.ImageServiceBuilder imageServiceBuilder() {
    return ImageService.builder()
        .imageRepository(new FakeImageRepository())
        .imageVariantService(new ImageVariantService())
        .imageProperties(new ImageProperties("/data/images"))
        .fileSystem(Jimfs.newFileSystem(Configuration.unix()))
        .itemResults(new FakeItemResultRepository())
        .events(_ -> {})
        .announcer(new ArtworkResultsAnnouncer(_ -> {}, new SimpleMeterRegistry()))
        .titleVisibility(everyTitleVisible());
  }
}
