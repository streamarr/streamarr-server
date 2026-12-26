package com.streamarr.server.controllers;

import com.streamarr.server.domain.streaming.SourceContainer;
import com.streamarr.server.domain.streaming.StreamDelivery;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.domain.subtitle.OriginalDocumentFormat;
import com.streamarr.server.exceptions.AuthorizationUnavailableException;
import com.streamarr.server.exceptions.InvalidSegmentPathException;
import com.streamarr.server.exceptions.StreamSessionStartsLaterException;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.authorization.AuthorizationService;
import com.streamarr.server.services.streaming.MissingStreamSessions;
import com.streamarr.server.services.streaming.PlaybackRequest;
import com.streamarr.server.services.streaming.StoredSegment;
import com.streamarr.server.services.streaming.StreamRequestUrl;
import com.streamarr.server.services.streaming.StreamSessionAccess;
import com.streamarr.server.services.streaming.StreamingService;
import com.streamarr.server.services.streaming.delivery.SegmentDelivery;
import com.streamarr.server.services.streaming.delivery.SegmentDeliveryCoordinator;
import com.streamarr.server.services.streaming.directplay.DirectPlayMetrics;
import com.streamarr.server.services.streaming.directplay.DirectPlaySource;
import com.streamarr.server.services.streaming.directplay.DirectPlaySourceService;
import com.streamarr.server.services.streaming.playlist.HlsPlaylistService;
import com.streamarr.server.services.streaming.playlist.StreamUrlQuery;
import com.streamarr.server.services.streaming.segment.SegmentNames;
import com.streamarr.server.services.streaming.subtitle.SubtitleLayerFile;
import com.streamarr.server.services.streaming.subtitle.SubtitleLayerFiles;
import com.streamarr.server.services.streaming.subtitle.SubtitleSegments;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.AbstractResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

@RestController
@RequestMapping("/api/stream/{sessionId}/{signedDecisions}")
@RequiredArgsConstructor
@PlaybackTokenParameter
@SignedDecisionsParameter
public class StreamController {

  private static final MediaType HLS_MEDIA_TYPE =
      MediaType.parseMediaType("application/vnd.apple.mpegurl");
  private static final MediaType WEBVTT_MEDIA_TYPE =
      MediaType.parseMediaType("text/vtt;charset=UTF-8");
  private static final MediaType MP4_MEDIA_TYPE = MediaType.parseMediaType("video/mp4");
  private static final MediaType SUBRIP_MEDIA_TYPE =
      MediaType.parseMediaType("application/x-subrip;charset=UTF-8");
  private static final MediaType ASS_MEDIA_TYPE =
      MediaType.parseMediaType("text/x-ssa;charset=UTF-8");
  // An application media type names a font when its subtype holds one of these words.
  private static final List<String> FONT_SUBTYPE_WORDS = List.of("font", "opentype");
  private static final String SOURCE_PATH = "/source.{extension}";
  private static final String MEDIA_SEGMENT_PATH_VARIABLE =
      "{segmentName:.+\\Q" + SegmentNames.MEDIA_SEGMENT_EXTENSION + "\\E}";
  // A stream session of either delivery serves the files of a subtitle layer.
  private static final Set<StreamDelivery> SUBTITLE_LAYER_DELIVERIES =
      Set.of(StreamDelivery.values());
  // trackNumber is the track's number in the media file's subtitle extraction.
  private static final String SUBTITLE_TRACK_PATH = "/subtitles/{trackNumber}";

  private final StreamingService streamingService;
  private final HlsPlaylistService playlistService;
  private final SegmentDeliveryCoordinator deliveryCoordinator;
  private final AuthorizationService authorizationService;
  private final DirectPlaySourceService directPlaySources;
  private final DirectPlayMetrics directPlayMetrics;
  private final SubtitleSegments subtitleSegments;
  private final SubtitleLayerFiles subtitleLayerFiles;
  private final MissingStreamSessions missingStreamSessions;

  @GetMapping("/multivariant.m3u8")
  @ApiResponse(responseCode = "200")
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(responseCode = "503", description = "Authorization unavailable", content = @Content)
  public ResponseEntity<String> getMultivariantPlaylist(@PathVariable UUID sessionId) {
    var session = accessStreamSession(sessionId);
    if (session.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    var playlist = playlistService.generateMultivariantPlaylist(session.get(), playbackToken());

    return ResponseEntity.ok().contentType(HLS_MEDIA_TYPE).body(playlist);
  }

  @GetMapping("/stream.m3u8")
  @ApiResponse(responseCode = "200")
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(responseCode = "503", description = "Authorization unavailable", content = @Content)
  public ResponseEntity<String> getMediaPlaylist(@PathVariable UUID sessionId) {
    var session = accessStreamSession(sessionId);
    if (session.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    var playlist =
        playlistService.generateMediaPlaylist(
            session.get(), StreamSession.defaultVariant(), playbackToken());

    return ResponseEntity.ok().contentType(HLS_MEDIA_TYPE).body(playlist);
  }

  @GetMapping("/" + SegmentNames.INITIALIZATION_SEGMENT_NAME)
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(mediaType = "video/mp4", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(
      responseCode = "206",
      description = "The requested byte range",
      content =
          @Content(mediaType = "video/mp4", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(
      responseCode = "416",
      description = "The requested range lies outside the segment",
      content = @Content)
  @ApiResponse(responseCode = "503", description = "Segment unavailable", content = @Content)
  public ResponseEntity<Resource> getInitSegment(@PathVariable UUID sessionId) {
    var session = accessStreamSession(sessionId);
    if (session.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    return serveSegment(
        session.get().getRegistration(),
        StreamSession.defaultVariant(),
        SegmentNames.INITIALIZATION_SEGMENT_NAME);
  }

  @GetMapping("/" + MEDIA_SEGMENT_PATH_VARIABLE)
  @ApiResponse(responseCode = "400", description = "Invalid segment path", content = @Content)
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(mediaType = "video/mp4", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(
      responseCode = "206",
      description = "The requested byte range",
      content =
          @Content(mediaType = "video/mp4", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(
      responseCode = "416",
      description = "The requested range lies outside the segment",
      content = @Content)
  @ApiResponse(responseCode = "503", description = "Segment unavailable", content = @Content)
  public ResponseEntity<Resource> getSegment(
      @PathVariable UUID sessionId, @PathVariable String segmentName) {
    validatePathSegment(segmentName);
    var session = accessStreamSession(sessionId);
    if (session.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    return serveSegment(
        session.get().getRegistration(), StreamSession.defaultVariant(), segmentName);
  }

  @GetMapping("/{variantLabel}/stream.m3u8")
  @ApiResponse(responseCode = "200")
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(responseCode = "400", description = "Invalid segment path", content = @Content)
  @ApiResponse(responseCode = "503", description = "Authorization unavailable", content = @Content)
  public ResponseEntity<String> getVariantMediaPlaylist(
      @PathVariable UUID sessionId, @PathVariable String variantLabel) {
    validatePathSegment(variantLabel);
    var session = accessStreamSession(sessionId);
    if (session.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    var s = session.get();
    if (hasNoVariant(s, variantLabel)) {
      return ResponseEntity.notFound().build();
    }

    var playlist = playlistService.generateMediaPlaylist(s, variantLabel, playbackToken());

    return ResponseEntity.ok().contentType(HLS_MEDIA_TYPE).body(playlist);
  }

  @GetMapping("/{variantLabel}/" + SegmentNames.INITIALIZATION_SEGMENT_NAME)
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(mediaType = "video/mp4", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(
      responseCode = "206",
      description = "The requested byte range",
      content =
          @Content(mediaType = "video/mp4", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(responseCode = "400", description = "Invalid segment path", content = @Content)
  @ApiResponse(
      responseCode = "416",
      description = "The requested range lies outside the segment",
      content = @Content)
  @ApiResponse(responseCode = "503", description = "Segment unavailable", content = @Content)
  public ResponseEntity<Resource> getVariantInitSegment(
      @PathVariable UUID sessionId, @PathVariable String variantLabel) {
    validatePathSegment(variantLabel);
    var session = accessStreamSession(sessionId);
    if (session.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    var s = session.get();
    if (hasNoVariant(s, variantLabel)) {
      return ResponseEntity.notFound().build();
    }

    return serveSegment(
        s.getRegistration(),
        variantLabel,
        SegmentNames.storedSegmentName(variantLabel, SegmentNames.INITIALIZATION_SEGMENT_NAME));
  }

  @GetMapping("/{variantLabel}/" + MEDIA_SEGMENT_PATH_VARIABLE)
  @ApiResponse(responseCode = "400", description = "Invalid segment path", content = @Content)
  @ApiResponse(responseCode = "503", description = "Segment unavailable", content = @Content)
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(mediaType = "video/mp4", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(
      responseCode = "206",
      description = "The requested byte range",
      content =
          @Content(mediaType = "video/mp4", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(
      responseCode = "416",
      description = "The requested range lies outside the segment",
      content = @Content)
  public ResponseEntity<Resource> getVariantSegment(
      @PathVariable UUID sessionId,
      @PathVariable String variantLabel,
      @PathVariable String segmentName) {
    validatePathSegment(variantLabel);
    validatePathSegment(segmentName);
    var session = accessStreamSession(sessionId);
    if (session.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    var s = session.get();
    if (hasNoVariant(s, variantLabel)) {
      return ResponseEntity.notFound().build();
    }

    return serveSegment(
        s.getRegistration(),
        variantLabel,
        SegmentNames.storedSegmentName(variantLabel, segmentName));
  }

  @GetMapping("/audio/{streamIndex}/stream.m3u8")
  @ApiResponse(responseCode = "200")
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(responseCode = "400", description = "Invalid segment path", content = @Content)
  @ApiResponse(responseCode = "503", description = "Authorization unavailable", content = @Content)
  public ResponseEntity<String> getAudioRenditionPlaylist(
      @PathVariable UUID sessionId, @PathVariable int streamIndex) {
    var session =
        accessStreamSession(sessionId)
            .filter(found -> found.getTranscodeDecision().deliversAudioRendition(streamIndex));
    if (session.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    var playlist = playlistService.generateAudioRenditionPlaylist(session.get(), playbackToken());

    return ResponseEntity.ok().contentType(HLS_MEDIA_TYPE).body(playlist);
  }

  @GetMapping("/audio/{streamIndex}/" + SegmentNames.INITIALIZATION_SEGMENT_NAME)
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(mediaType = "video/mp4", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(
      responseCode = "206",
      description = "The requested byte range",
      content =
          @Content(mediaType = "video/mp4", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(responseCode = "400", description = "Invalid segment path", content = @Content)
  @ApiResponse(
      responseCode = "416",
      description = "The requested range lies outside the segment",
      content = @Content)
  @ApiResponse(responseCode = "503", description = "Segment unavailable", content = @Content)
  public ResponseEntity<Resource> getAudioRenditionInitSegment(
      @PathVariable UUID sessionId, @PathVariable int streamIndex) {
    return serveAudioRendition(sessionId, streamIndex, SegmentNames.INITIALIZATION_SEGMENT_NAME);
  }

  @GetMapping("/audio/{streamIndex}/" + MEDIA_SEGMENT_PATH_VARIABLE)
  @ApiResponse(responseCode = "400", description = "Invalid segment path", content = @Content)
  @ApiResponse(responseCode = "503", description = "Segment unavailable", content = @Content)
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(mediaType = "video/mp4", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(
      responseCode = "206",
      description = "The requested byte range",
      content =
          @Content(mediaType = "video/mp4", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(
      responseCode = "416",
      description = "The requested range lies outside the segment",
      content = @Content)
  public ResponseEntity<Resource> getAudioRenditionSegment(
      @PathVariable UUID sessionId,
      @PathVariable int streamIndex,
      @PathVariable String segmentName) {
    validatePathSegment(segmentName);
    return serveAudioRendition(sessionId, streamIndex, segmentName);
  }

  private ResponseEntity<Resource> serveAudioRendition(
      UUID sessionId, int streamIndex, String segmentName) {
    var session = accessStreamSession(sessionId);
    if (session.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    // The coordinator trusts its caller to have checked that the stream is one of the session's
    // renditions (ADR 0043).
    if (!session.get().getTranscodeDecision().deliversAudioRendition(streamIndex)) {
      return ResponseEntity.notFound().build();
    }

    return serveDelivery(
        deliveryCoordinator.deliverAudioRendition(
            session.get().getRegistration(), streamIndex, segmentName));
  }

  /**
   * Serves the media playlist of the stream session's WebVTT rendition of a text subtitle track.
   */
  @GetMapping(SUBTITLE_TRACK_PATH + "/stream.m3u8")
  @ApiResponse(responseCode = "200")
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  public ResponseEntity<String> getSubtitlePlaylist(
      @PathVariable UUID sessionId, @PathVariable int trackNumber) {
    var session =
        accessStreamSession(sessionId)
            .filter(found -> found.findSubtitleRendition(trackNumber).isPresent());
    if (session.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    var playlist = playlistService.generateSubtitlePlaylist(session.get(), playbackToken());

    return ResponseEntity.ok().contentType(HLS_MEDIA_TYPE).body(playlist);
  }

  /** Serves one WebVTT segment of the stream session's rendition of a text subtitle track. */
  @GetMapping(SUBTITLE_TRACK_PATH + "/segment{segmentIndex:\\d+}.vtt")
  @ApiResponse(
      responseCode = "200",
      content = @Content(mediaType = "text/vtt", schema = @Schema(type = "string")))
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  public ResponseEntity<String> getSubtitleSegment(
      @PathVariable UUID sessionId, @PathVariable int trackNumber, @PathVariable int segmentIndex) {
    var session = accessStreamSession(sessionId);
    if (session.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    var segment = subtitleSegments.segment(session.get(), trackNumber, segmentIndex);
    if (segment.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    return ResponseEntity.ok().contentType(WEBVTT_MEDIA_TYPE).body(segment.get());
  }

  /**
   * Serves a subtitle track's original document as the subtitle extraction wrote it — a text
   * track's document or a PGS track's SUP document — for a client's subtitle layer (ADR 0112). A
   * stream session of either delivery serves it.
   */
  @GetMapping(SUBTITLE_TRACK_PATH + "/original")
  @ApiResponse(
      responseCode = "200",
      content = {
        @Content(mediaType = "application/x-subrip", schema = @Schema(type = "string")),
        @Content(mediaType = "text/x-ssa", schema = @Schema(type = "string")),
        @Content(
            mediaType = "application/octet-stream",
            schema = @Schema(type = "string", format = "binary"))
      })
  @ApiResponse(
      responseCode = "206",
      description = "The requested byte range",
      content = {
        @Content(mediaType = "application/x-subrip", schema = @Schema(type = "string")),
        @Content(mediaType = "text/x-ssa", schema = @Schema(type = "string")),
        @Content(
            mediaType = "application/octet-stream",
            schema = @Schema(type = "string", format = "binary"))
      })
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(
      responseCode = "416",
      description = "The requested range lies outside the document",
      content = @Content)
  public ResponseEntity<Resource> getOriginalDocument(
      @PathVariable UUID sessionId, @PathVariable int trackNumber) {
    return accessStreamSession(sessionId, SUBTITLE_LAYER_DELIVERIES)
        .flatMap(session -> subtitleLayerFiles.openOriginalDocument(session, trackNumber))
        .map(document -> layerFileAnswer(document.file(), mediaTypeOf(document.format())))
        .orElseGet(() -> ResponseEntity.notFound().build());
  }

  /**
   * Serves one font of the media file byte for byte, for a subtitle layer that draws an ASS
   * original document (ADR 0112). {@code attachmentIndex} is the index of the font's attachment
   * stream.
   */
  @GetMapping("/fonts/{attachmentIndex:\\d+}")
  @ApiResponse(
      responseCode = "200",
      description =
          "The font. Its media type is the one that the media file states, parameters included,"
              + " when that type names a font, and application/octet-stream otherwise",
      content = {
        @Content(mediaType = "font/*", schema = @Schema(type = "string", format = "binary")),
        @Content(mediaType = "application/*", schema = @Schema(type = "string", format = "binary"))
      })
  @ApiResponse(
      responseCode = "206",
      description = "The requested byte range",
      content = {
        @Content(mediaType = "font/*", schema = @Schema(type = "string", format = "binary")),
        @Content(mediaType = "application/*", schema = @Schema(type = "string", format = "binary"))
      })
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(
      responseCode = "416",
      description = "The requested range lies outside the font",
      content = @Content)
  public ResponseEntity<Resource> getFont(
      @PathVariable UUID sessionId, @PathVariable int attachmentIndex) {
    return accessStreamSession(sessionId, SUBTITLE_LAYER_DELIVERIES)
        .flatMap(session -> subtitleLayerFiles.openFont(session, attachmentIndex))
        .map(font -> layerFileAnswer(font.file(), fontMediaTypeOf(font.mediaType())))
        .orElseGet(() -> ResponseEntity.notFound().build());
  }

  private static ResponseEntity<Resource> layerFileAnswer(
      SubtitleLayerFile file, MediaType mediaType) {
    closeWhenRequestCompletes(SubtitleLayerFile.class, file::close);
    var request = currentRequest();
    if (HttpMethod.HEAD.matches(request.getMethod())) {
      return layerFileHeaders(file, mediaType);
    }

    var resource =
        OpenedFileResource.builder()
            .length(file.length())
            .streams(file::newInputStream)
            .description("subtitle layer file")
            .build();
    var range = request.getHeader(HttpHeaders.RANGE);
    return unsatisfiableRangeAnswer(range, resource, file.length())
        .orElseGet(() -> ResponseEntity.ok().contentType(mediaType).body(resource));
  }

  // A range applies only to GET (RFC 9110 section 14.2), and Spring's implicit HEAD reads the
  // whole file and discards it, so this answers the headers without a range and without a body.
  private static ResponseEntity<Resource> layerFileHeaders(
      SubtitleLayerFile file, MediaType mediaType) {
    return ResponseEntity.ok()
        .contentType(mediaType)
        .contentLength(file.length())
        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
        .build();
  }

  private static MediaType mediaTypeOf(OriginalDocumentFormat format) {
    return switch (format) {
      case SUBRIP -> SUBRIP_MEDIA_TYPE;
      case ASS -> ASS_MEDIA_TYPE;
      case PGS -> MediaType.APPLICATION_OCTET_STREAM;
    };
  }

  private static MediaType fontMediaTypeOf(Optional<String> stated) {
    return stated
        .filter(StreamController::isPrintableAscii)
        .flatMap(StreamController::parsedMediaType)
        .filter(StreamController::namesAFont)
        .orElse(MediaType.APPLICATION_OCTET_STREAM);
  }

  // The stated type becomes a header, and a quoted parameter value may hold any character.
  private static boolean isPrintableAscii(String stated) {
    return stated.chars().allMatch(character -> character >= ' ' && character <= '~');
  }

  // A browser runs script in a type it draws as a document, so only a font's type is answered.
  private static boolean namesAFont(MediaType type) {
    var subtype = type.getSubtype();
    if (!type.isConcrete() || subtype.contains("+")) {
      return false;
    }

    return switch (type.getType()) {
      case "font" -> true;
      case "application" -> FONT_SUBTYPE_WORDS.stream().anyMatch(subtype::contains);
      default -> false;
    };
  }

  private static Optional<MediaType> parsedMediaType(String stated) {
    try {
      return Optional.of(MediaType.parseMediaType(stated));
    } catch (InvalidMediaTypeException _) {
      return Optional.empty();
    }
  }

  /**
   * Serves a direct-play session's source file, ranges included. Each request checks live playback
   * authority when it starts; a response already streaming is not cut when the authority ends.
   */
  @GetMapping(SOURCE_PATH)
  @ApiResponse(
      responseCode = "200",
      content =
          @Content(mediaType = "video/*", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(
      responseCode = "206",
      description = "The requested byte range",
      content =
          @Content(mediaType = "video/*", schema = @Schema(type = "string", format = "binary")))
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(
      responseCode = "416",
      description = "The requested range lies outside the file",
      content = @Content)
  @ApiResponse(responseCode = "503", description = "Authorization unavailable", content = @Content)
  public ResponseEntity<Resource> getSource(
      @PathVariable UUID sessionId,
      @PathVariable String extension,
      @RequestHeader(name = HttpHeaders.RANGE, required = false) String range) {
    var answer = sourceAnswer(sessionId, extension, range);
    directPlayMetrics.countAnswer(statusSent(answer, range));
    return answer;
  }

  // Spring answers a satisfiable range with 206 when it writes an OK answer's body.
  private static int statusSent(ResponseEntity<Resource> answer, String range) {
    var status = answer.getStatusCode().value();
    if (status == HttpStatus.OK.value() && range != null) {
      return HttpStatus.PARTIAL_CONTENT.value();
    }

    return status;
  }

  private ResponseEntity<Resource> sourceAnswer(UUID sessionId, String extension, String range) {
    var source = openSource(sessionId, extension);
    if (source.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    var resource = new OpenedSourceResource(source.get());
    return unsatisfiableRangeAnswer(range, resource, resource.contentLength())
        .orElseGet(() ->
            ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(source.get().container().getMediaType()))
                .body(resource));
  }

  /**
   * Answers the headers of the direct-play source alone. A range applies only to {@code GET} (RFC
   * 9110 section 14.2), so this ignores one.
   */
  @RequestMapping(value = SOURCE_PATH, method = RequestMethod.HEAD)
  @ApiResponse(responseCode = "200")
  @ApiResponse(responseCode = "404", description = "Stream resource not found", content = @Content)
  @ApiResponse(responseCode = "503", description = "Authorization unavailable", content = @Content)
  public ResponseEntity<Void> getSourceHeaders(
      @PathVariable UUID sessionId, @PathVariable String extension) {
    var answer = sourceHeaders(sessionId, extension);
    directPlayMetrics.countAnswer(answer.getStatusCode().value());
    return answer;
  }

  private ResponseEntity<Void> sourceHeaders(UUID sessionId, String extension) {
    var source = openSource(sessionId, extension);
    if (source.isEmpty()) {
      return ResponseEntity.notFound().build();
    }

    // Spring's implicit HEAD reads the whole file and discards it, so this answers without a body.
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType(source.get().container().getMediaType()))
        .contentLength(source.get().length())
        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
        .build();
  }

  private Optional<DirectPlaySource> openSource(UUID sessionId, String extension) {
    var source =
        accessStreamSession(sessionId, Set.of(StreamDelivery.DIRECT_PLAY))
            .filter(session -> servesExtension(session, extension))
            .flatMap(directPlaySources::open);
    source.ifPresent(opened -> closeWhenRequestCompletes(DirectPlaySource.class, opened::close));
    return source;
  }

  private static boolean servesExtension(StreamSession session, String extension) {
    return session
        .getSourceContainer()
        .map(SourceContainer::getExtension)
        .filter(extension::equals)
        .isPresent();
  }

  // Spring writes the body after this controller returns, so the request's end closes the file.
  private static void closeWhenRequestCompletes(Class<?> opened, Runnable close) {
    RequestContextHolder.currentRequestAttributes()
        .registerDestructionCallback(opened.getName(), close, RequestAttributes.SCOPE_REQUEST);
  }

  // Spring's own 416 still writes the whole resource as its body.
  private static Optional<ResponseEntity<Resource>> unsatisfiableRangeAnswer(
      String range, Resource resource, long length) {
    if (range == null || isSatisfiable(range, resource)) {
      return Optional.empty();
    }

    return Optional.of(
        ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
            .header(HttpHeaders.CONTENT_RANGE, "bytes */" + length)
            .build());
  }

  private static boolean isSatisfiable(String range, Resource resource) {
    try {
      HttpRange.toResourceRegions(HttpRange.parseRanges(range), resource);
      return true;
    } catch (IllegalArgumentException _) {
      return false;
    }
  }

  private ResponseEntity<Resource> serveSegment(
      StreamSessionRegistration registration, String variantLabel, String segmentName) {
    return serveDelivery(deliveryCoordinator.deliver(registration, variantLabel, segmentName));
  }

  private static ResponseEntity<Resource> serveDelivery(SegmentDelivery delivery) {
    return switch (delivery) {
      case SegmentDelivery.Ready(var segment) -> segmentAnswer(segment);
      case SegmentDelivery.SessionEnded() -> ResponseEntity.notFound().build();
      case SegmentDelivery.PassedOver() -> ResponseEntity.notFound().build();
      case SegmentDelivery.Cancelled() ->
          ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
      // Deliberately no Retry-After and no body: the player's own retry/ABR machinery is the
      // designed reaction (ADR 0019).
      case SegmentDelivery.Unrecoverable() ->
          ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    };
  }

  private static ResponseEntity<Resource> segmentAnswer(StoredSegment segment) {
    closeWhenRequestCompletes(StoredSegment.class, segment::close);
    var request = currentRequest();
    var resource =
        OpenedFileResource.builder()
            .length(segment.length())
            .streams(segment::newInputStream)
            .description("stored segment")
            .build();
    var range = request.getHeader(HttpHeaders.RANGE);
    return unsatisfiableRangeAnswer(range, resource, segment.length())
        .or(() -> TomcatSendfile.answer(request, segment, MP4_MEDIA_TYPE))
        .orElseGet(() -> ResponseEntity.ok().contentType(MP4_MEDIA_TYPE).body(resource));
  }

  private static HttpServletRequest currentRequest() {
    return ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes())
        .getRequest();
  }

  private boolean hasNoVariant(StreamSession session, String variantLabel) {
    return session.getVariants().stream().noneMatch(v -> v.label().equals(variantLabel));
  }

  /**
   * The token echoed into playlist segment URLs is the signature-verified one from the security
   * context, never the raw {@code ?t=} parameter — the value written into the response is always
   * server-validated, and the media player carries the same token it authenticated with.
   */
  private String playbackToken() {
    return authorizationService.currentTokenValue();
  }

  private Optional<StreamSession> accessStreamSession(UUID sessionId) {
    return accessStreamSession(sessionId, Set.of(StreamDelivery.HLS));
  }

  // A stream session that the process lacks starts again from the URL's signed decisions (ADR
  // 0119), once more when it ends before the request accesses it. A refusal starts nothing.
  private Optional<StreamSession> accessStreamSession(
      UUID sessionId, Set<StreamDelivery> deliveries) {
    var request =
        PlaybackRequest.builder()
            .streamSessionId(sessionId)
            .identity(identityBoundTo(sessionId))
            .deliveries(deliveries)
            .build();
    if (!ensureStreamSessionPresent(request)) {
      return Optional.empty();
    }

    var access = streamingService.accessSession(request);
    if (access instanceof StreamSessionAccess.Missing && ensureStreamSessionPresent(request)) {
      access = streamingService.accessSession(request);
    }

    return access.granted();
  }

  // A playback token is worth exactly the one stream session it was minted for.
  private AuthenticatedIdentity identityBoundTo(UUID sessionId) {
    var identity = authorizationService.currentIdentity();
    if (!sessionId.equals(identity.streamSessionId())) {
      throw new AccessDeniedException("Playback token is not valid for this stream session.");
    }

    return identity;
  }

  private boolean ensureStreamSessionPresent(PlaybackRequest request) {
    var sessionId = request.streamSessionId();
    return missingStreamSessions.ensureStreamSessionPresent(
        sessionId, () -> requestUrl(sessionId), request.identity());
  }

  // Every handler maps below the class's path, which always names the signed decisions.
  @SuppressWarnings("unchecked")
  private static StreamRequestUrl requestUrl(UUID sessionId) {
    var request = currentRequest();
    var variables =
        (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
    return new StreamRequestUrl(
        sessionId,
        variables.get("signedDecisions"),
        Optional.ofNullable(request.getParameter(StreamUrlQuery.PLAYBACK_SESSION)));
  }

  private void validatePathSegment(String segment) {
    if (segment.contains("..") || segment.contains("/") || segment.contains("\\")) {
      throw new InvalidSegmentPathException(segment);
    }
  }

  @ExceptionHandler(InvalidSegmentPathException.class)
  public ResponseEntity<Void> handleInvalidSegmentPath() {
    return ResponseEntity.badRequest().build();
  }

  @ExceptionHandler({
    AuthorizationUnavailableException.class,
    StreamSessionStartsLaterException.class
  })
  public ResponseEntity<Void> handleUnavailable() {
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
  }

  /**
   * Serves the file the request opened: every range reads from that file, so no range opens a name
   * again. It takes its container's name, because Spring labels multi-range parts by that name.
   */
  private static final class OpenedSourceResource extends AbstractResource {

    private final DirectPlaySource source;

    private OpenedSourceResource(DirectPlaySource source) {
      this.source = source;
    }

    @Override
    public InputStream getInputStream() {
      return source.newInputStream();
    }

    @Override
    public long contentLength() {
      return source.length();
    }

    @Override
    public String getFilename() {
      return "source." + source.container().getExtension();
    }

    @Override
    public String getDescription() {
      return "direct-play source " + getFilename();
    }

    @Override
    public boolean equals(Object other) {
      return this == other;
    }

    @Override
    public int hashCode() {
      return System.identityHashCode(this);
    }
  }

  /**
   * Serves the file that the request opened. Spring reads one stream for each range, and each
   * stream starts at the file's first byte.
   */
  @Builder
  private static final class OpenedFileResource extends AbstractResource {

    private final long length;
    private final Supplier<InputStream> streams;
    private final String description;

    @Override
    public InputStream getInputStream() {
      return streams.get();
    }

    @Override
    public long contentLength() {
      return length;
    }

    @Override
    public String getDescription() {
      return description;
    }

    @Override
    public boolean equals(Object other) {
      return this == other;
    }

    @Override
    public int hashCode() {
      return System.identityHashCode(this);
    }
  }
}
