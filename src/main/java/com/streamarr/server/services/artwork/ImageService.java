package com.streamarr.server.services.artwork;

import com.streamarr.server.domain.media.ArtworkPriority;
import com.streamarr.server.domain.media.ArtworkStepsAttempt;
import com.streamarr.server.domain.media.Image;
import com.streamarr.server.domain.media.ImageEntityType;
import com.streamarr.server.domain.media.ImageFormat;
import com.streamarr.server.domain.media.ImageSize;
import com.streamarr.server.domain.media.ImageType;
import com.streamarr.server.domain.media.ItemOutcome;
import com.streamarr.server.domain.media.ItemResult;
import com.streamarr.server.domain.media.ItemStep;
import com.streamarr.server.exceptions.ImageStorageException;
import com.streamarr.server.properties.ImageProperties;
import com.streamarr.server.repositories.media.ImageRepository;
import com.streamarr.server.repositories.media.ItemResultRepository;
import com.streamarr.server.services.artwork.events.ArtworkResultsStoredEvent;
import com.streamarr.server.services.events.library.CollectablesChangedEvent;
import com.streamarr.server.services.metadata.ImageVariantService;
import com.streamarr.server.services.metadata.ImageVariantService.GeneratedVariant;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Slf4j
@Service
@Builder
@RequiredArgsConstructor
public class ImageService {

  static final String ANNOUNCEMENT_FAILURES_METRIC =
      "streamarr.artwork.result_announcement_failures";

  private static final Pattern CONTENT_SHA256 = Pattern.compile("[0-9a-f]{64}");

  private record ArtworkIdentity(
      UUID entityId, ImageEntityType entityType, ImageType imageType, String key) {}

  private final ImageRepository imageRepository;
  private final ImageVariantService imageVariantService;
  private final ImageProperties imageProperties;
  private final FileSystem fileSystem;
  private final ItemResultRepository itemResults;
  private final ApplicationEventPublisher events;
  private final MeterRegistry meterRegistry;

  public record ProcessedImage(List<Image> images, List<Path> writtenFiles) {}

  public ProcessedImage processImage(
      byte[] originalData, ImageType imageType, UUID entityId, ImageEntityType entityType) {
    return processImage(originalData, imageType, entityId, entityType, null);
  }

  public ProcessedImage processImage(
      byte[] originalData,
      ImageType imageType,
      UUID entityId,
      ImageEntityType entityType,
      String key) {
    var variants = imageVariantService.generateVariants(originalData, imageType);
    var contentSha256 = sha256(originalData);
    var writtenFiles = new ArrayList<Path>();

    try {
      var images = new ArrayList<Image>();

      for (var variant : variants) {
        var imageId = UUID.randomUUID();
        var relativePath =
            relativeFolderOf(entityType, entityId, imageType) + "/" + fileNameOf(variant, imageId);
        var absolutePath = resolveAbsolutePath(relativePath);

        Files.createDirectories(absolutePath.getParent());
        Files.write(absolutePath, variant.data());
        writtenFiles.add(absolutePath);

        images.add(
            Image.builder()
                .id(imageId)
                .entityId(entityId)
                .entityType(entityType)
                .imageType(imageType)
                .variant(variant.variant())
                .width(variant.width())
                .height(variant.height())
                .blurHash(variant.blurHash())
                .ambientColors(variant.ambientColors())
                .key(key)
                .contentSha256(contentSha256)
                .path(relativePath)
                .build());
      }

      return new ProcessedImage(images, writtenFiles);
    } catch (Exception e) {
      deleteFiles(writtenFiles);
      throw new ImageStorageException(e);
    }
  }

  private static String sha256(byte[] data) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  /**
   * Inserts absent artwork with the attempt's success in one transaction; artwork another attempt
   * stored stays. Throws ObsoleteArtworkStepsAttemptException when the generation was replaced or
   * the target deleted.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void saveImages(List<Image> images, ArtworkStepsAttempt attempt) {
    var insertedImageIds = imageRepository.insertAllIfAbsent(images, attempt);
    var first = images.getFirst();
    var storedKey = first.getKey();
    if (insertedImageIds.isEmpty()) {
      storedKey = storedKeyOf(first);
    }

    itemResults.overwrite(savedArtwork(first, attempt, storedKey));
    publishArtworkChange(first);
    announceStoredResult(first);

    for (var image : images) {
      if (insertedImageIds.contains(image.getId()) || imageRepository.existsById(image.getId())) {
        continue;
      }

      deleteFile(resolveAbsolutePath(image.getPath()));
    }
  }

  /**
   * Replaces one logical artwork with its success in one transaction; the last commit wins (ADR
   * 0031). Throws ObsoleteArtworkStepsAttemptException as {@link #saveImages} does.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void replaceImages(ProcessedImage replacement, ArtworkStepsAttempt attempt) {
    if (replacement.images().isEmpty()) {
      deleteFiles(replacement.writtenFiles());
      return;
    }

    var cleanupDeferred = deferReplacementFileCleanupUntilRollback(replacement.writtenFiles());

    try {
      validateContentSha256(replacement.images());
      validateArtworkIdentity(replacement.images());
      validateVariantSet(replacement.images());
      var replacedPaths = imageRepository.replaceLogicalArtwork(replacement.images(), attempt);
      var first = replacement.images().getFirst();
      itemResults.overwrite(savedArtwork(first, attempt, first.getKey()));
      publishArtworkChange(first);
      announceStoredResult(first);
      deleteFilesAfterCommit(resolveAbsolutePaths(replacedPaths));
    } catch (RuntimeException e) {
      if (!cleanupDeferred) {
        deleteFiles(replacement.writtenFiles());
      }
      throw e;
    }
  }

  private void publishArtworkChange(Image image) {
    if (image.getEntityType() == ImageEntityType.PERSON
        || image.getEntityType() == ImageEntityType.COMPANY) {
      return;
    }

    events.publishEvent(new CollectablesChangedEvent(Set.of(image.getEntityId())));
  }

  // A wait for primary artwork reads the target once the result commits, before old files go.
  private void announceStoredResult(Image image) {
    if (ArtworkPriority.of(image.getEntityType()) == ArtworkPriority.PRIMARY) {
      var stored = new ArtworkResultsStoredEvent(image.getEntityId());
      runAfterCommit(() -> announce(stored));
    }
  }

  // The image has committed, so a failed listener must not delete its files or stop the cleanup
  // that follows; a wait still finds the result at its next full read.
  private void announce(ArtworkResultsStoredEvent stored) {
    try {
      events.publishEvent(stored);
    } catch (RuntimeException e) {
      meterRegistry.counter(ANNOUNCEMENT_FAILURES_METRIC).increment();
      log.warn("Could not announce the stored artwork results of {}", stored.targetId(), e);
    }
  }

  private String storedKeyOf(Image image) {
    var stored =
        imageRepository
            .findByEntityIdAndEntityTypeAndImageType(
                image.getEntityId(), image.getEntityType(), image.getImageType())
            .stream()
            .findFirst();
    if (stored.isEmpty()) {
      return image.getKey();
    }

    return stored.get().getKey();
  }

  private static ItemResult savedArtwork(
      Image image, ArtworkStepsAttempt attempt, String sourceKey) {
    return ItemResult.builder()
        .itemId(image.getEntityId())
        .itemType(image.getEntityType())
        .step(ItemStep.ARTWORK)
        .imageType(image.getImageType())
        .outcome(new ItemOutcome.Succeeded())
        .sourceKey(sourceKey)
        .attemptedAt(attempt.attemptedAt())
        .artworkGeneration(attempt.generation())
        .build();
  }

  private void validateContentSha256(List<Image> images) {
    var invalidHash =
        images.stream()
            .map(Image::getContentSha256)
            .anyMatch(hash -> hash == null || !CONTENT_SHA256.matcher(hash).matches());
    if (invalidHash) {
      throw new IllegalArgumentException(
          "Replacement contentSha256 must be 64 lowercase hexadecimal characters");
    }

    var expectedHash = images.getFirst().getContentSha256();
    if (images.stream().anyMatch(image -> !expectedHash.equals(image.getContentSha256()))) {
      throw new IllegalArgumentException("Replacement variants must have the same contentSha256");
    }
  }

  private void validateArtworkIdentity(List<Image> images) {
    var identityCount =
        images.stream()
            .map(image ->
                new ArtworkIdentity(
                    image.getEntityId(),
                    image.getEntityType(),
                    image.getImageType(),
                    image.getKey()))
            .distinct()
            .count();
    if (identityCount != 1) {
      throw new IllegalArgumentException("Replacement variants must describe one logical artwork");
    }
  }

  private void validateVariantSet(List<Image> images) {
    var variants = EnumSet.copyOf(images.stream().map(Image::getVariant).toList());
    if (images.size() != ImageSize.values().length
        || !variants.equals(EnumSet.allOf(ImageSize.class))) {
      throw new IllegalArgumentException(
          "Replacement must contain exactly one of every image variant");
    }
  }

  private boolean deferReplacementFileCleanupUntilRollback(List<Path> replacementFiles) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      return false;
    }

    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status != TransactionSynchronization.STATUS_COMMITTED) {
              deleteFiles(replacementFiles);
            }
          }
        });
    return true;
  }

  private void deleteFilesAfterCommit(List<Path> files) {
    runAfterCommit(() -> deleteFiles(files));
  }

  private static void runAfterCommit(Runnable action) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      action.run();
      return;
    }

    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            action.run();
          }
        });
  }

  public Optional<Image> findById(UUID imageId) {
    return imageRepository.findById(imageId);
  }

  public List<Image> findByEntity(UUID entityId, ImageEntityType entityType) {
    return imageRepository.findByEntityIdAndEntityType(entityId, entityType);
  }

  /** Reads the images of every given entity of one type in one query. */
  public List<Image> findByEntities(Collection<UUID> entityIds, ImageEntityType entityType) {
    return imageRepository.findByEntityTypeAndEntityIdIn(entityType, entityIds);
  }

  public byte[] readImageFile(Image image) throws IOException {
    var absolutePath = resolveAbsolutePath(image.getPath());
    return Files.readAllBytes(absolutePath);
  }

  /**
   * Locks the movies against new artwork and results, and deletes their artwork files after the
   * current transaction commits. Call it in the transaction that deletes the movies, before
   * deleting them; deleting a movie deletes its image rows.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void prepareMovieDeletion(Collection<UUID> movieIds) {
    deleteFilesAfterCommit(
        resolveAbsolutePaths(imageRepository.lockMoviesAndFindArtworkPaths(movieIds)));
  }

  /** Prepares the series, with their seasons and episodes, like {@link #prepareMovieDeletion}. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void prepareSeriesDeletion(Collection<UUID> seriesIds) {
    deleteFilesAfterCommit(
        resolveAbsolutePaths(imageRepository.lockSeriesAndFindArtworkPaths(seriesIds)));
  }

  private List<Path> resolveAbsolutePaths(List<String> relativePaths) {
    return relativePaths.stream().map(this::resolveAbsolutePath).toList();
  }

  private static String relativeFolderOf(
      ImageEntityType entityType, UUID entityId, ImageType imageType) {
    return String.join(
        "/", entityType.name().toLowerCase(), entityId.toString(), imageType.name().toLowerCase());
  }

  private static String fileNameOf(GeneratedVariant variant, UUID imageId) {
    var format = ImageFormat.ofBytes(variant.data()).orElseThrow();
    return variant.variant().name().toLowerCase() + "-" + imageId + "." + format.getExtension();
  }

  private Path resolveAbsolutePath(String relativePath) {
    return fileSystem.getPath(imageProperties.storagePath()).resolve(relativePath);
  }

  public void deleteFiles(List<Path> files) {
    for (var file : files) {
      deleteFile(file);
    }
  }

  private void deleteFile(Path file) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException e) {
      log.warn("Failed to delete image file: {}", file, e);
    }
  }
}
