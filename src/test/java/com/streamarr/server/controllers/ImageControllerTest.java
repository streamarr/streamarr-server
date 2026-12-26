package com.streamarr.server.controllers;

import static com.streamarr.server.fakes.TestImages.OPAQUE_TEAL;
import static com.streamarr.server.fakes.TestImages.alphaOfCornerPixel;
import static com.streamarr.server.fakes.TestImages.centrePixelOf;
import static com.streamarr.server.fakes.TestImages.createGifImage;
import static com.streamarr.server.fakes.TestImages.createPngImageWithTransparentBorder;
import static com.streamarr.server.fakes.TestImages.createSolidPngImage;
import static com.streamarr.server.fakes.TestImages.createTestImage;
import static com.streamarr.server.fixtures.ArtworkStepsAttemptFixture.attemptFor;
import static com.streamarr.server.fixtures.AuthenticatedIdentityFixture.profileScopedBuilder;
import static com.streamarr.server.fixtures.ImageServiceFixture.imageServiceBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Named.named;
import static org.springframework.http.HttpHeaders.IF_NONE_MATCH;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import com.streamarr.server.domain.media.Image;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.ImageSize;
import com.streamarr.server.domain.media.ImageType;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy.RatingCeiling;
import com.streamarr.server.fakes.FakeAuthorizationService;
import com.streamarr.server.fakes.FakeImageRepository;
import com.streamarr.server.properties.ImageProperties;
import com.streamarr.server.services.artwork.ImageService;
import com.streamarr.server.services.metadata.ImageVariantService;
import com.streamarr.server.services.visibility.TitleVisibilityService;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;

@Tag("UnitTest")
@DisplayName("Image Controller Tests")
class ImageControllerTest {

  private static final Instant ATTEMPTED_AT = Instant.parse("2026-09-23T10:00:00Z");

  private MockMvc mockMvc;
  private FakeImageRepository imageRepository;
  private ImageService imageService;
  private FileSystem fileSystem;

  @BeforeEach
  void setUp() {
    imageRepository = new FakeImageRepository();
    fileSystem = Jimfs.newFileSystem(Configuration.unix());
    var imageProperties = new ImageProperties("/data/images");
    var imageVariantService = new ImageVariantService();
    imageService =
        imageServiceBuilder()
            .imageRepository(imageRepository)
            .imageVariantService(imageVariantService)
            .imageProperties(imageProperties)
            .fileSystem(fileSystem)
            .build();
    var controller =
        new ImageController(
            imageService, new FakeAuthorizationService(profileScopedBuilder().build()));
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
  }

  @Test
  @DisplayName("Should return JPEG bytes with correct content type when image exists")
  void shouldReturnJpegBytesWithCorrectContentTypeWhenImageExists() throws Exception {
    var imageData = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    var image = createImageWithFile(imageData);

    var result =
        mockMvc
            .perform(get("/api/images/{imageId}", image.getId()))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("image/jpeg");
    assertThat(result.getResponse().getContentAsByteArray()).isEqualTo(imageData);
  }

  @Test
  @DisplayName(
      "Should serve every variant as a transparent PNG when artwork has transparent pixels")
  void shouldServeEveryVariantAsTransparentPngWhenArtworkHasTransparentPixels() throws Exception {
    var companyId = UUID.randomUUID();
    var logo =
        imageService.processImage(
            createPngImageWithTransparentBorder(),
            ImageType.LOGO,
            companyId,
            ImageEntityType.COMPANY);
    imageService.saveImages(logo.images(), attemptFor(logo.images()));

    for (var image :
        imageRepository.findByEntityIdAndEntityType(companyId, ImageEntityType.COMPANY)) {
      var response =
          mockMvc
              .perform(get("/api/images/{imageId}", image.getId()))
              .andExpect(status().isOk())
              .andReturn()
              .getResponse();

      assertThat(response.getContentType())
          .as("%s content type", image.getVariant())
          .isEqualTo("image/png");
      assertThat(alphaOfCornerPixel(response.getContentAsByteArray()))
          .as("%s corner alpha", image.getVariant())
          .isZero();
      assertThat(centrePixelOf(response.getContentAsByteArray()))
          .as("%s centre pixel", image.getVariant())
          .isEqualTo(OPAQUE_TEAL);
    }
  }

  @Test
  @DisplayName("Should answer image/png when a file named .jpg holds PNG bytes")
  void shouldAnswerImagePngWhenFileNamedJpgHoldsPngBytes() throws Exception {
    var image = createImageWithFile(createSolidPngImage(16, 16, 0x00A0A0));

    var result =
        mockMvc
            .perform(get("/api/images/{imageId}", image.getId()))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("image/png");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("storedBytesThatAreNeitherJpegNorPng")
  @DisplayName("Should answer application/octet-stream when stored bytes are neither JPEG nor PNG")
  void shouldAnswerOctetStreamWhenStoredBytesAreNeitherJpegNorPng(byte[] storedBytes)
      throws Exception {
    var image = createImageWithFile(storedBytes);

    var result =
        mockMvc
            .perform(get("/api/images/{imageId}", image.getId()))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentType()).isEqualTo("application/octet-stream");
  }

  private static Stream<Named<byte[]>> storedBytesThatAreNeitherJpegNorPng() {
    var png = createSolidPngImage(16, 16, 0x00A0A0);
    return Stream.of(
        named("an empty file", new byte[0]),
        named("a GIF", createGifImage()),
        named("a PNG signature cut one byte short", Arrays.copyOf(png, 7)),
        named("a JPEG start-of-image marker alone", new byte[] {(byte) 0xFF, (byte) 0xD8}));
  }

  @Test
  @DisplayName("Should return 404 when image not found")
  void shouldReturn404WhenImageNotFound() throws Exception {
    mockMvc
        .perform(get("/api/images/{imageId}", UUID.randomUUID()))
        .andExpect(status().isNotFound());
  }

  @Test
  @DisplayName("Should allow private long-lived caching when image exists")
  void shouldAllowPrivateLongLivedCachingWhenImageExists() throws Exception {
    var image = createImageWithFile(new byte[] {1, 2, 3});

    var result =
        mockMvc
            .perform(get("/api/images/{imageId}", image.getId()))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getHeader("Cache-Control"))
        .isEqualTo("max-age=31536000, private, immutable");
  }

  @Test
  @DisplayName("Should return 304 without a body when If-None-Match carries the current ETag")
  void shouldReturn304WithoutBodyWhenIfNoneMatchCarriesCurrentETag() throws Exception {
    var image = createImageWithFile(new byte[] {1, 2, 3});
    var currentETag = quoted(image.getId());

    var result =
        mockMvc
            .perform(get("/api/images/{imageId}", image.getId()).header(IF_NONE_MATCH, currentETag))
            .andExpect(status().isNotModified())
            .andReturn();

    assertThat(result.getResponse().getContentAsByteArray()).isEmpty();
    assertThat(result.getResponse().getHeaders("ETag")).containsExactly(currentETag);
  }

  @Test
  @DisplayName("Should return the full image when If-None-Match carries a stale ETag")
  void shouldReturnFullImageWhenIfNoneMatchCarriesStaleETag() throws Exception {
    var imageData = new byte[] {1, 2, 3};
    var image = createImageWithFile(imageData);

    var result =
        mockMvc
            .perform(
                get("/api/images/{imageId}", image.getId())
                    .header(IF_NONE_MATCH, quoted(UUID.randomUUID())))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getContentAsByteArray()).isEqualTo(imageData);
  }

  @Test
  @DisplayName("Should keep the caching headers on a 304 so the client can revalidate again")
  void shouldKeepCachingHeadersOnNotModified() throws Exception {
    var image = createImageWithFile(new byte[] {1, 2, 3});

    var result =
        mockMvc
            .perform(
                get("/api/images/{imageId}", image.getId())
                    .header(IF_NONE_MATCH, quoted(image.getId())))
            .andExpect(status().isNotModified())
            .andReturn();

    assertThat(result.getResponse().getHeader("Cache-Control"))
        .isEqualTo("max-age=31536000, private, immutable");
  }

  @Test
  @DisplayName("Should revalidate without reading the image file")
  void shouldRevalidateWithoutReadingTheImageFile() throws Exception {
    var image = createImageWithoutFile();

    mockMvc
        .perform(
            get("/api/images/{imageId}", image.getId())
                .header(IF_NONE_MATCH, quoted(image.getId())))
        .andExpect(status().isNotModified());
  }

  @Test
  @DisplayName(
      "Should keep the cached image bytes stable when the same artwork is saved again after another"
          + " service found no image")
  void
      shouldKeepTheCachedImageBytesStableWhenTheSameArtworkIsSavedAgainAfterAnotherServiceFoundNoImage()
          throws Exception {
    var entityId = UUID.randomUUID();
    var firstImageData = createTestImage(600, 900);
    var secondImageData = createTestImage(600, 600);
    var secondImageService =
        imageServiceBuilder().imageRepository(imageRepository).fileSystem(fileSystem).build();

    assertThat(secondImageService.findByEntity(entityId, ImageEntityType.MOVIE)).isEmpty();

    var firstResult =
        imageService.processImage(
            firstImageData, ImageType.POSTER, entityId, ImageEntityType.MOVIE);
    imageService.saveImages(firstResult.images(), attemptFor(firstResult.images()));

    var image =
        imageRepository
            .findByEntityIdAndEntityTypeAndImageType(
                entityId, ImageEntityType.MOVIE, ImageType.POSTER)
            .stream()
            .filter(candidate -> candidate.getVariant() == ImageSize.SMALL)
            .findFirst()
            .orElseThrow();
    var firstResponse =
        mockMvc
            .perform(get("/api/images/{imageId}", image.getId()))
            .andExpect(status().isOk())
            .andReturn();
    var originalETag = firstResponse.getResponse().getHeader("ETag");

    var secondResult =
        secondImageService.processImage(
            secondImageData, ImageType.POSTER, entityId, ImageEntityType.MOVIE);
    secondImageService.saveImages(secondResult.images(), attemptFor(secondResult.images()));

    assertThat(secondImageService.readImageFile(image))
        .isEqualTo(firstResponse.getResponse().getContentAsByteArray());

    mockMvc
        .perform(get("/api/images/{imageId}", image.getId()).header(IF_NONE_MATCH, originalETag))
        .andExpect(status().isNotModified());
  }

  @Test
  @DisplayName("Should include ETag header when image exists")
  void shouldIncludeETagHeaderWhenImageExists() throws Exception {
    var image = createImageWithFile(new byte[] {1, 2, 3});

    var result =
        mockMvc
            .perform(get("/api/images/{imageId}", image.getId()))
            .andExpect(status().isOk())
            .andReturn();

    assertThat(result.getResponse().getHeader("ETag")).contains(image.getId().toString());
  }

  @Test
  @DisplayName("Should return 500 when image file cannot be read")
  void shouldReturn500WhenImageFileCannotBeRead() throws Exception {
    var image = createImageWithoutFile();

    mockMvc
        .perform(get("/api/images/{imageId}", image.getId()))
        .andExpect(status().isInternalServerError());
  }

  @Test
  @DisplayName("Should return 503 when the server cannot read what the Profile may see")
  void shouldReturn503WhenServerCannotReadWhatProfileMaySee() throws Exception {
    var authorization = new FakeAuthorizationService(profileScopedBuilder().build());
    authorization.limitTitlesTo(new RatingCeiling(10, "US"));
    var images =
        imageServiceBuilder()
            .imageRepository(imageRepository)
            .titleVisibility(
                new TitleVisibilityService(
                    authorization,
                    _ -> {
                      throw new DataAccessResourceFailureException("Closed");
                    }))
            .build();
    var failing =
        MockMvcBuilders.standaloneSetup(new ImageController(images, authorization)).build();

    for (var imageId : List.of(createImageWithoutFile().getId(), UUID.randomUUID())) {
      failing
          .perform(get("/api/images/{imageId}", imageId))
          .andExpect(status().isServiceUnavailable());
    }
  }

  @ParameterizedTest
  @MethodSource("failuresOfTheDatabase")
  @DisplayName("Should return 503 when the server cannot read which title an image belongs to")
  void shouldReturn503WhenServerCannotReadWhichTitleImageBelongsTo(RuntimeException failure)
      throws Exception {
    var closed =
        new FakeImageRepository() {
          @Override
          public Optional<Image> findById(UUID id) {
            throw failure;
          }
        };
    var authorization = new FakeAuthorizationService(profileScopedBuilder().build());
    var images = imageServiceBuilder().imageRepository(closed).build();
    var failing =
        MockMvcBuilders.standaloneSetup(new ImageController(images, authorization)).build();

    for (var imageId : List.of(createImageWithoutFile().getId(), UUID.randomUUID())) {
      failing
          .perform(get("/api/images/{imageId}", imageId))
          .andExpect(status().isServiceUnavailable());
    }
  }

  static Stream<RuntimeException> failuresOfTheDatabase() {
    return Stream.of(
        new DataAccessResourceFailureException("Closed"),
        new CannotCreateTransactionException("Closed"));
  }

  private Image createImageWithFile(byte[] data) throws IOException {
    var image = createImageWithoutFile();
    var absolutePath = fileSystem.getPath("/data/images").resolve(image.getPath());

    Files.createDirectories(absolutePath.getParent());
    Files.write(absolutePath, data);

    return image;
  }

  private Image createImageWithoutFile() {
    var entityId = UUID.randomUUID();

    return imageRepository.save(
        Image.builder()
            .entityId(entityId)
            .entityType(ImageEntityType.MOVIE)
            .imageType(ImageType.POSTER)
            .variant(ImageSize.SMALL)
            .width(185)
            .height(278)
            .path("movie/" + entityId + "/poster/small.jpg")
            .build());
  }

  private static String quoted(UUID imageId) {
    return "\"" + imageId + "\"";
  }
}
