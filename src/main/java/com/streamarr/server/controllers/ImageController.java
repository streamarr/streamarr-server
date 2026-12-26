package com.streamarr.server.controllers;

import com.streamarr.server.domain.media.ImageFormat;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.services.artwork.ImageService;
import com.streamarr.server.services.authorization.AuthorizationService;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.WebRequest;

@Slf4j
@RestController
@RequestMapping("/api/images")
@RequiredArgsConstructor
public class ImageController {

  /**
   * Bytes never change under an image id: each file path includes the row id, and a row is deleted
   * only with its file. Private, because images sit behind SCOPE_PROFILE.
   */
  private static final CacheControl PRIVATE_IMMUTABLE =
      CacheControl.maxAge(Duration.ofDays(365)).cachePrivate().immutable();

  private final ImageService imageService;
  private final AuthorizationService authorizationService;

  @GetMapping("/{imageId}")
  @ApiResponse(
      responseCode = "200",
      description =
          "The image. Its media type is read from its bytes. Artwork is stored as JPEG or PNG. A"
              + " file stored before that rule can hold other bytes, such as an empty file, and"
              + " is answered as application/octet-stream.",
      content = {
        @Content(
            mediaType = MediaType.IMAGE_JPEG_VALUE,
            schema = @Schema(type = "string", format = "binary")),
        @Content(
            mediaType = MediaType.IMAGE_PNG_VALUE,
            schema = @Schema(type = "string", format = "binary")),
        @Content(
            mediaType = MediaType.APPLICATION_OCTET_STREAM_VALUE,
            schema = @Schema(type = "string", format = "binary"))
      })
  @ApiResponse(responseCode = "304", description = "Not modified", content = @Content)
  @ApiResponse(responseCode = "404", description = "Image not found", content = @Content)
  @ApiResponse(responseCode = "500", description = "Image could not be read", content = @Content)
  @ApiResponse(responseCode = "503", description = "Authorization unavailable", content = @Content)
  public ResponseEntity<byte[]> getImage(@PathVariable UUID imageId, WebRequest request) {
    var imageOpt = imageService.findById(authorizationService.currentIdentity(), imageId);

    if (imageOpt.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    if (request.checkNotModified(imageId.toString())) {
      return ResponseEntity.status(HttpStatus.NOT_MODIFIED).cacheControl(PRIVATE_IMMUTABLE).build();
    }

    try {
      var imageData = imageService.readImageFile(imageOpt.get());

      return ResponseEntity.ok()
          .contentType(mediaTypeOf(imageData))
          .cacheControl(PRIVATE_IMMUTABLE)
          .eTag(imageId.toString())
          .body(imageData);
    } catch (IOException e) {
      log.error("Failed to read image file for id: {}", imageId, e);
      return ResponseEntity.internalServerError().build();
    }
  }

  @ExceptionHandler(AuthorizationUnavailableException.class)
  public ResponseEntity<Void> handleUnavailable() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
  }

  // Without the image's row the server does not know which title to check.
  @ExceptionHandler({DataAccessException.class, TransactionException.class})
  public ResponseEntity<Void> handleUnreadableRow(RuntimeException failure) {
    log.error("The database could not say which title an image belongs to", failure);
    return handleUnavailable();
  }

  private static MediaType mediaTypeOf(byte[] imageData) {
    return ImageFormat.ofBytes(imageData)
        .map(format -> MediaType.parseMediaType(format.getMediaType()))
        .orElse(MediaType.APPLICATION_OCTET_STREAM);
  }
}
