package com.streamarr.server.services.streaming.local;

import static com.streamarr.server.fixtures.Registrations.reg;
import static com.streamarr.server.fixtures.StoredSegments.acceptedStreamSessionIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Feature;
import com.google.common.jimfs.Jimfs;
import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.exceptions.FileShrankException;
import com.streamarr.server.exceptions.InvalidSegmentPathException;
import com.streamarr.server.fakes.ThrowingFileSystemWrapper;
import com.streamarr.server.fakes.ThrowingFileSystemWrapper.Hooks;
import com.streamarr.server.fixtures.StoredSegments;
import com.streamarr.server.fixtures.StreamSessionFolders;
import com.streamarr.server.services.streaming.SegmentPublication;
import com.streamarr.server.services.streaming.SegmentStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("UnitTest")
@DisplayName("Local Segment Store Tests")
class LocalSegmentStoreTest {

  private static final String VARIANT_INITIALIZATION_SEGMENT = "720p/init.mp4";
  private static final String VARIANT_MEDIA_SEGMENT = "720p/segment0.m4s";
  private static final int CONTENDERS = 8;
  private static final int RACE_ROUNDS = 25;
  // Without the per-name lock, only some rounds of a media race interleave a check and a move.
  private static final int MEDIA_RACE_ROUNDS = 100;

  @TempDir Path tempDir;

  private LocalSegmentStore store;

  @BeforeEach
  void setUp() {
    store = new LocalSegmentStore(tempDir);
  }

  @AfterEach
  void tearDown() {
    store.shutdown();
  }

  @Test
  @DisplayName(
      "Should create the stream session's folder when the stream session publishes its first"
          + " segment")
  void shouldCreateStreamSessionsFolderWhenStreamSessionPublishesItsFirstSegment() {
    var sessionId = acceptedStreamSessionIn(store);

    store.storeSegment(reg(sessionId), "segment0.m4s", "segment data".getBytes());

    assertThat(sessionFolder().resolve("segment0.m4s"))
        .isRegularFile()
        .hasBinaryContent("segment data".getBytes());
  }

  @Test
  @DisplayName("Should name the folder after the registration when the first segment is published")
  void shouldNameTheFolderAfterTheRegistrationWhenTheFirstSegmentIsPublished() {
    var registration = StreamSessionRegistration.forStartOf(UUID.randomUUID());
    store.acceptSegmentsOf(registration);

    store.storeSegment(registration, "segment0.m4s", "segment data".getBytes());

    assertThat(tempDir.resolve(registration.id().toString()).resolve("segment0.m4s"))
        .hasBinaryContent("segment data".getBytes());
  }

  @Test
  @DisplayName(
      "Should keep one folder for a stream session when the stream session publishes several"
          + " segments")
  void shouldKeepOneFolderForStreamSessionWhenStreamSessionPublishesSeveralSegments()
      throws IOException {
    var sessionId = acceptedStreamSessionIn(store);

    store.storeSegment(reg(sessionId), "init.mp4", "ftyp moov".getBytes());
    store.storeSegment(reg(sessionId), "segment0.m4s", "moof mdat".getBytes());

    assertThat(entryNames(tempDir)).hasSize(1);
    assertThat(entryNames(sessionFolder())).containsExactlyInAnyOrder("init.mp4", "segment0.m4s");
  }

  @Test
  @DisplayName("Should read segment data when the segment was published")
  void shouldReadSegmentDataWhenSegmentWasPublished() {
    var sessionId = acceptedStreamSessionIn(store);
    var expectedBytes = "segment data".getBytes();
    store.storeSegment(reg(sessionId), "segment0.m4s", expectedBytes);

    var result = StoredSegments.bytes(store, sessionId, "segment0.m4s");

    assertThat(result).isEqualTo(expectedBytes);
  }

  @Test
  @DisplayName("Should find no segment when opening a name that was never published")
  void shouldFindNoSegmentWhenOpeningNameThatWasNeverPublished() {
    var sessionId = acceptedStreamSessionIn(store);
    store.storeSegment(reg(sessionId), "segment0.m4s", "segment data".getBytes());

    assertThat(store.openSegment(reg(sessionId), "segment1.m4s")).isEmpty();
  }

  @Test
  @DisplayName("Should find no segment when opening one for a session without an output directory")
  void shouldFindNoSegmentWhenOpeningOneForSessionWithoutOutputDirectory() {
    assertThat(store.openSegment(reg(UUID.randomUUID()), "segment0.m4s")).isEmpty();
  }

  @Test
  @DisplayName(
      "Should read from the first byte when a second stream of an opened segment is opened")
  void shouldReadFromTheFirstByteWhenASecondStreamOfAnOpenedSegmentIsOpened() throws IOException {
    var sessionId = acceptedStreamSessionIn(store);
    store.storeSegment(reg(sessionId), "segment0.m4s", new byte[] {7, 8, 9});

    try (var opened = store.openSegment(reg(sessionId), "segment0.m4s").orElseThrow();
        var first = opened.newInputStream();
        var second = opened.newInputStream()) {
      assertThat(first.read()).isEqualTo(7);
      assertThat(second).hasBinaryContent(new byte[] {7, 8, 9});
      assertThat(first.readAllBytes()).containsExactly(8, 9);
      assertThat(first.read()).isEqualTo(-1);
    }
  }

  @Test
  @DisplayName("Should fail the read past the remaining byte when an opened segment shrinks")
  void shouldFailTheReadPastTheRemainingByteWhenAnOpenedSegmentShrinks() throws IOException {
    var sessionId = acceptedStreamSessionIn(store);
    var name = "segment0.m4s";
    store.storeSegment(reg(sessionId), name, new byte[] {-1, 2, 3, 4});
    var path = sessionFolder().resolve(name);

    try (var opened = store.openSegment(reg(sessionId), name).orElseThrow();
        var stream = opened.newInputStream();
        var writer = FileChannel.open(path, StandardOpenOption.WRITE)) {
      writer.truncate(1);

      assertThat(stream.read()).isEqualTo(255);
      assertThatThrownBy(stream::read).isInstanceOf(FileShrankException.class);
    }
  }

  @Test
  @DisplayName("Should read from the byte after the skipped ones when a stream skips ahead")
  void shouldReadFromByteAfterSkippedOnesWhenStreamSkipsAhead() throws IOException {
    var sessionId = acceptedStreamSessionIn(store);
    store.storeSegment(reg(sessionId), "segment0.m4s", new byte[] {7, 8, 9, 10});

    try (var opened = store.openSegment(reg(sessionId), "segment0.m4s").orElseThrow();
        var stream = opened.newInputStream()) {
      assertThat(stream.skip(-1)).isZero();
      assertThat(stream.skip(2)).isEqualTo(2);
      assertThat(stream.read()).isEqualTo(9);
    }
  }

  @Test
  @DisplayName("Should skip ahead without reading the stored bytes when a stream skips")
  void shouldSkipAheadWithoutReadingStoredBytesWhenStreamSkips() throws IOException {
    var sessionId = acceptedStreamSessionIn(store);
    store.storeSegment(reg(sessionId), "segment0.m4s", new byte[] {7, 8, 9, 10});

    try (var opened = store.openSegment(reg(sessionId), "segment0.m4s").orElseThrow();
        var stream = opened.newInputStream()) {
      // With the file emptied under the opened segment, a skip that read the bytes it passes
      // over would find none and skip nothing.
      Files.write(sessionFolder().resolve("segment0.m4s"), new byte[0]);

      assertThat(stream.skip(3)).isEqualTo(3);
    }
  }

  @Test
  @DisplayName("Should skip only the remaining bytes when a stream skips past the segment's end")
  void shouldSkipOnlyRemainingBytesWhenStreamSkipsPastSegmentEnd() throws IOException {
    var sessionId = acceptedStreamSessionIn(store);
    store.storeSegment(reg(sessionId), "segment0.m4s", new byte[] {7, 8, 9, 10});

    try (var opened = store.openSegment(reg(sessionId), "segment0.m4s").orElseThrow();
        var stream = opened.newInputStream()) {
      assertThat(stream.skip(1)).isEqualTo(1);
      assertThat(stream.skip(Long.MAX_VALUE)).isEqualTo(3);
      assertThat(stream.read()).isEqualTo(-1);
    }
  }

  @Test
  @DisplayName(
      "Should keep an opened segment readable when its stream session's segments are deleted")
  void shouldKeepOpenedSegmentReadableWhenItsSessionsSegmentsAreDeleted() {
    var sessionId = acceptedStreamSessionIn(store);
    var segmentData = "remote segment".getBytes();
    store.storeSegment(reg(sessionId), "segment0.m4s", segmentData);

    try (var opened = store.openSegment(reg(sessionId), "segment0.m4s").orElseThrow()) {
      store.deleteSegmentsOf(reg(sessionId));

      assertThat(opened.length()).isEqualTo(segmentData.length);
      assertThat(opened.newInputStream()).hasBinaryContent(segmentData);
    }
  }

  @Test
  @DisplayName("Should delete directory and contents when segments are deleted")
  void shouldDeleteDirectoryAndContentsWhenSegmentsAreDeleted() {
    var sessionId = acceptedStreamSessionIn(store);
    store.storeSegment(reg(sessionId), "segment0.m4s", "data".getBytes());
    store.storeSegment(reg(sessionId), VARIANT_MEDIA_SEGMENT, "data".getBytes());

    var sessionFolder = sessionFolder();

    store.deleteSegmentsOf(reg(sessionId));

    assertThat(sessionFolder).doesNotExist();
  }

  @Test
  @DisplayName("Should not throw when deleting segments of a nonexistent start")
  void shouldNotThrowWhenDeletingSegmentsOfANonexistentStart() {
    var sessionId = UUID.randomUUID();

    assertThatNoException().isThrownBy(() -> store.deleteSegmentsOf(reg(sessionId)));
  }

  @Test
  @DisplayName("Should report a missing segment when session has no output directory")
  void shouldReportMissingSegmentWhenSessionHasNoOutputDirectory() {
    var sessionId = acceptedStreamSessionIn(store);

    // In remote mode nothing creates the directory until a worker's first upload; the miss must
    // read as "not yet present", never as an error.
    assertThat(store.segmentExists(reg(sessionId), "segment0.m4s")).isFalse();
  }

  @Test
  @DisplayName("Should reject segment name when path traversal is attempted")
  void shouldRejectSegmentNameWhenPathTraversalIsAttempted() {
    var registration = reg(acceptedStreamSessionIn(store));
    store.storeSegment(registration, "segment0.m4s", "data".getBytes());

    assertThatThrownBy(() -> store.openSegment(registration, "../../etc/passwd.m4s"))
        .isInstanceOf(InvalidSegmentPathException.class);
  }

  @Test
  @DisplayName("Should read segment when name includes valid subdirectory")
  void shouldReadSegmentWhenNameIncludesValidSubdirectory() {
    var sessionId = acceptedStreamSessionIn(store);
    store.storeSegment(reg(sessionId), "segment0.m4s", "default variant".getBytes());
    store.storeSegment(reg(sessionId), VARIANT_MEDIA_SEGMENT, "720p variant".getBytes());

    var result = StoredSegments.bytes(store, sessionId, VARIANT_MEDIA_SEGMENT);

    assertThat(result).isEqualTo("720p variant".getBytes());
  }

  @Test
  @DisplayName("Should store a complete segment when a remote upload is published")
  void shouldStoreCompleteSegmentWhenRemoteUploadIsPublished() {
    var sessionId = acceptedStreamSessionIn(store);
    var segmentData = "remote segment".getBytes();
    var segmentName = "720p/segment0.m4s";

    assertThat(store.segmentExists(reg(sessionId), segmentName)).isFalse();

    store.storeSegment(reg(sessionId), segmentName, segmentData);

    assertThat(store.segmentExists(reg(sessionId), segmentName)).isTrue();
    assertThat(StoredSegments.bytes(store, sessionId, segmentName)).isEqualTo(segmentData);
  }

  @Test
  @DisplayName(
      "Should let only the server's user read and write a published segment when the volume has"
          + " POSIX permissions")
  void shouldLetOnlyServersUserReadAndWritePublishedSegmentWhenVolumeHasPosixPermissions()
      throws IOException {
    var sessionId = acceptedStreamSessionIn(store);

    store.storeSegment(reg(sessionId), "segment0.m4s", "moof mdat".getBytes());

    var published = sessionFolder().resolve("segment0.m4s");
    assertThat(Files.getPosixFilePermissions(published))
        .containsExactlyInAnyOrder(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
  }

  @Test
  @DisplayName("Should keep the stored media segment when its name is published again")
  void shouldKeepStoredMediaSegmentWhenItsNameIsPublishedAgain() {
    var sessionId = acceptedStreamSessionIn(store);
    var stored = "moof mdat from the first job attempt".getBytes();
    store.storeSegment(reg(sessionId), "720p/segment0.m4s", stored);

    var publication =
        store.storeSegment(
            reg(sessionId), "720p/segment0.m4s", "moof mdat from a later one".getBytes());

    assertThat(publication).isEqualTo(SegmentPublication.PUBLISHED);
    assertThat(StoredSegments.bytes(store, sessionId, "720p/segment0.m4s")).isEqualTo(stored);
  }

  @Test
  @DisplayName(
      "Should keep the stored initialization segment when a different one is published for the variant")
  void shouldKeepStoredInitializationSegmentWhenDifferentOneIsPublishedForVariant() {
    var sessionId = acceptedStreamSessionIn(store);
    var stored = "ftyp moov from encoder A".getBytes();
    store.storeSegment(reg(sessionId), "720p/init.mp4", stored);

    var publication =
        store.storeSegment(reg(sessionId), "720p/init.mp4", "ftyp moov from encoder B".getBytes());

    assertThat(publication).isEqualTo(SegmentPublication.INITIALIZATION_SEGMENT_DIFFERS);
    assertThat(StoredSegments.bytes(store, sessionId, "720p/init.mp4")).isEqualTo(stored);
  }

  @Test
  @DisplayName(
      "Should publish an initialization segment when it matches the one stored for the variant")
  void shouldPublishInitializationSegmentWhenItMatchesOneStoredForVariant() {
    var sessionId = acceptedStreamSessionIn(store);
    var stored = "ftyp moov from encoder A".getBytes();
    store.storeSegment(reg(sessionId), "init.mp4", stored);

    var publication = store.storeSegment(reg(sessionId), "init.mp4", stored.clone());

    assertThat(publication).isEqualTo(SegmentPublication.PUBLISHED);
    assertThat(StoredSegments.bytes(store, sessionId, "init.mp4")).isEqualTo(stored);
  }

  @Test
  @DisplayName(
      "Should store exactly one initialization segment when differing ones are published concurrently")
  void shouldStoreExactlyOneInitializationSegmentWhenDifferingOnesArePublishedConcurrently() {
    assertExactlyOneContenderStoredPerRace(store);
  }

  @Test
  @DisplayName(
      "Should store the first initialization segment when the segment volume cannot create hard links")
  void shouldStoreFirstInitializationSegmentWhenSegmentVolumeCannotCreateHardLinks()
      throws IOException {
    try (var volume = volumeWithoutHardLinks()) {
      var linklessStore = new LocalSegmentStore(volume.getPath("/segments"));
      var sessionId = acceptedStreamSessionIn(linklessStore);
      var initialization = "ftyp moov from encoder A".getBytes();

      var publication =
          linklessStore.storeSegment(
              reg(sessionId), VARIANT_INITIALIZATION_SEGMENT, initialization);

      assertThat(publication).isEqualTo(SegmentPublication.PUBLISHED);
      assertThat(StoredSegments.bytes(linklessStore, sessionId, VARIANT_INITIALIZATION_SEGMENT))
          .isEqualTo(initialization);
    }
  }

  @Test
  @DisplayName(
      "Should store exactly one initialization segment when differing ones race on a volume that cannot create hard links")
  void shouldStoreExactlyOneInitializationSegmentWhenDifferingOnesRaceOnVolumeWithoutHardLinks()
      throws IOException {
    try (var volume = volumeWithoutHardLinks()) {
      assertExactlyOneContenderStoredPerRace(new LocalSegmentStore(volume.getPath("/segments")));
    }
  }

  /** Like exFAT and some network mounts: renames work, hard links do not. */
  private static FileSystem volumeWithoutHardLinks() {
    return Jimfs.newFileSystem(
        Configuration.unix().toBuilder()
            .setSupportedFeatures(
                Feature.SYMBOLIC_LINKS, Feature.SECURE_DIRECTORY_STREAM, Feature.FILE_CHANNEL)
            .build());
  }

  private static void assertExactlyOneContenderStoredPerRace(SegmentStore store) {
    for (var round = 0; round < RACE_ROUNDS; round++) {
      var sessionId = acceptedStreamSessionIn(store);

      var stored = contendersStoredByConcurrentPublication(store, sessionId);

      assertThat(stored).as("contenders stored in round %s", round).hasSize(1);
      assertThat(StoredSegments.bytes(store, sessionId, VARIANT_INITIALIZATION_SEGMENT))
          .isEqualTo(contenderInitialization(stored.getFirst()));
    }
  }

  private static List<Integer> contendersStoredByConcurrentPublication(
      SegmentStore store, UUID sessionId) {
    var prepared =
        IntStream.range(0, CONTENDERS)
            .mapToObj(contender ->
                appended(
                    store.prepareSegment(reg(sessionId), VARIANT_INITIALIZATION_SEGMENT),
                    contenderInitialization(contender)))
            .toList();
    var publications = afterConcurrentPublication(prepared, Function.identity());
    return IntStream.range(0, CONTENDERS)
        .filter(contender -> publications.get(contender) == SegmentPublication.PUBLISHED)
        .boxed()
        .toList();
  }

  @Test
  @DisplayName(
      "Should never change a stored media segment when differing ones are published concurrently")
  void shouldNeverChangeStoredMediaSegmentWhenDifferingOnesArePublishedConcurrently() {
    for (var round = 0; round < MEDIA_RACE_ROUNDS; round++) {
      var sessionId = acceptedStreamSessionIn(store);

      var readsAfterPublication = readsAfterConcurrentMediaPublication(sessionId);

      var stored = StoredSegments.bytes(store, sessionId, VARIANT_MEDIA_SEGMENT);
      assertThat(readsAfterPublication)
          .as("bytes each contender read after its own publication in round %s", round)
          .hasSize(CONTENDERS)
          .allSatisfy(read -> assertThat(read).isEqualTo(stored));
    }
  }

  // Each contender reads the stored segment as soon as its own publication returns.
  private List<byte[]> readsAfterConcurrentMediaPublication(UUID sessionId) {
    var prepared =
        IntStream.range(0, CONTENDERS)
            .mapToObj(contender ->
                appended(
                    store.prepareSegment(reg(sessionId), VARIANT_MEDIA_SEGMENT),
                    ("moof mdat from encoder " + contender).getBytes()))
            .toList();
    return afterConcurrentPublication(
        prepared, _ -> StoredSegments.bytes(store, sessionId, VARIANT_MEDIA_SEGMENT));
  }

  // Publishes every prepared segment at once and answers, in order, what each contender saw
  // straight after its own publication returned.
  private static <T> List<T> afterConcurrentPublication(
      List<SegmentStore.PreparedSegment> prepared,
      Function<SegmentPublication, T> afterPublication) {
    var start = new CountDownLatch(1);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var contenders =
          prepared.stream()
              .map(segment ->
                  CompletableFuture.supplyAsync(
                      () -> afterPublication.apply(publishAfter(start, segment)), executor))
              .toList();
      start.countDown();
      return contenders.stream()
          .map(contender -> contender.orTimeout(5, TimeUnit.SECONDS).join())
          .toList();
    }
  }

  private static SegmentStore.PreparedSegment appended(
      SegmentStore.PreparedSegment prepared, byte[] data) {
    prepared.append(ByteBuffer.wrap(data));
    return prepared;
  }

  private static byte[] contenderInitialization(int contender) {
    return ("encoder " + contender).getBytes();
  }

  private static SegmentPublication publishAfter(
      CountDownLatch start, SegmentStore.PreparedSegment prepared) {
    try (prepared) {
      if (!start.await(5, TimeUnit.SECONDS)) {
        throw new AssertionError("Timed out waiting for the race to start");
      }

      return prepared.publish();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  @Test
  @DisplayName("Should store the appended chunks in order when a prepared segment is published")
  void shouldStoreAppendedChunksInOrderWhenPreparedSegmentIsPublished() {
    var sessionId = acceptedStreamSessionIn(store);

    try (var prepared = store.prepareSegment(reg(sessionId), "720p/segment0.m4s")) {
      prepared.append(ByteBuffer.wrap("remote ".getBytes()));
      prepared.append(ByteBuffer.wrap("segment".getBytes()));
      assertThat(store.segmentExists(reg(sessionId), "720p/segment0.m4s")).isFalse();

      prepared.publish();
    }

    assertThat(StoredSegments.bytes(store, sessionId, "720p/segment0.m4s"))
        .isEqualTo("remote segment".getBytes());
    assertThat(tempDir)
        .as("no temporary upload file remains beside the session's folder")
        .isDirectoryNotContaining("glob:**.tmp");
  }

  @Test
  @DisplayName("Should not expose a prepared segment when publication has not occurred")
  void shouldNotExposePreparedSegmentWhenPublicationHasNotOccurred() {
    var sessionId = acceptedStreamSessionIn(store);
    var segmentData = "remote segment".getBytes();

    try (var prepared =
        appended(store.prepareSegment(reg(sessionId), "720p/segment0.m4s"), segmentData)) {
      assertThat(StreamSessionFolders.in(tempDir)).isEmpty();
      assertThat(store.segmentExists(reg(sessionId), "720p/segment0.m4s")).isFalse();

      prepared.publish();
    }

    assertThat(StoredSegments.bytes(store, sessionId, "720p/segment0.m4s")).isEqualTo(segmentData);
  }

  @Test
  @DisplayName("Should discard a prepared segment when it is closed without publication")
  void shouldDiscardPreparedSegmentWhenClosedWithoutPublication() {
    var sessionId = acceptedStreamSessionIn(store);

    try (var _ =
        appended(
            store.prepareSegment(reg(sessionId), "720p/segment0.m4s"),
            "remote segment".getBytes())) {
      assertThat(StreamSessionFolders.in(tempDir)).isEmpty();
    }

    assertThat(tempDir).isEmptyDirectory();
  }

  @Test
  @DisplayName("Should translate cleanup I/O failure when a prepared segment is closed")
  void shouldTranslateCleanupIoFailureWhenPreparedSegmentIsClosed() throws Exception {
    var prepared =
        appended(
            store.prepareSegment(reg(acceptedStreamSessionIn(store)), "720p/segment0.m4s"),
            "remote segment".getBytes());
    Path temporary;
    try (var files = Files.list(tempDir)) {
      temporary = files.findFirst().orElseThrow();
    }
    Files.delete(temporary);
    Files.createDirectory(temporary);
    Files.writeString(temporary.resolve("undeletable-child"), "data");

    assertThatThrownBy(prepared::close)
        .isInstanceOf(UncheckedIOException.class)
        .hasMessage("Failed to clean up segment upload: 720p/segment0.m4s")
        .cause()
        .isInstanceOf(IOException.class);
  }

  @Test
  @DisplayName(
      "Should escalate an I/O failure when a media segment's stored state cannot be determined")
  void shouldEscalateIoFailureWhenMediaSegmentStoredStateCannotBeDetermined() throws Exception {
    var registration = reg(acceptedStreamSessionIn(store));
    plantUnresolvableLink(registration.streamSessionId(), "segment0.m4s");

    assertThatThrownBy(() -> store.storeSegment(registration, "segment0.m4s", new byte[] {0x47}))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessageContaining("segment0.m4s");
  }

  @Test
  @DisplayName(
      "Should escalate an I/O failure when an initialization segment's stored state cannot be determined")
  void shouldEscalateIoFailureWhenInitializationSegmentStoredStateCannotBeDetermined()
      throws Exception {
    var registration = reg(acceptedStreamSessionIn(store));
    plantUnresolvableLink(registration.streamSessionId(), "init.mp4");

    assertThatThrownBy(() -> store.storeSegment(registration, "init.mp4", new byte[] {0x47}))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessageContaining("init.mp4");
  }

  // A soft link that names itself: looking the name up fails, so the file system can say neither
  // that a segment is stored there nor that none is.
  private void plantUnresolvableLink(UUID sessionId, String segmentName) throws IOException {
    store.storeSegment(reg(sessionId), "segment1.m4s", "moof mdat".getBytes());
    var link = sessionFolder().resolve(segmentName);
    Files.createSymbolicLink(link, link.getFileName());
  }

  @Test
  @DisplayName("Should escalate an I/O failure when the session path is not a directory")
  void shouldEscalateIoFailureWhenSessionPathIsNotDirectory() throws Exception {
    try (var volume = Jimfs.newFileSystem(Configuration.unix())) {
      // A plain file that takes the folder's name first makes every write fail as real IO.
      var occupiedVolume =
          ThrowingFileSystemWrapper.withHooks(
              volume,
              Hooks.builder()
                  .beforeNewEntry(
                      writingAFileAtEachNewEntryDirectlyInside(volume.getPath("/segments")))
                  .build());
      var occupiedStore = new LocalSegmentStore(occupiedVolume.getPath("/segments"));
      var registration = reg(acceptedStreamSessionIn(occupiedStore));

      // Deliberately NOT TranscodeException: the delivery loop swallows that type as a stream
      // session's end, so a genuine storage failure must surface as UncheckedIOException instead.
      assertThatThrownBy(
              () -> occupiedStore.storeSegment(registration, "segment0.m4s", new byte[] {0x47}))
          .isInstanceOf(UncheckedIOException.class)
          .hasRootCauseInstanceOf(NotDirectoryException.class);
    }
  }

  private static Consumer<Path> writingAFileAtEachNewEntryDirectlyInside(Path folder) {
    return entry -> {
      if (!folder.equals(entry.getParent())) {
        return;
      }

      try {
        Files.writeString(entry, "not a directory");
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    };
  }

  @Test
  @DisplayName("Should reject a stored segment when its path escapes the session directory")
  void shouldRejectStoredSegmentWhenPathEscapesSessionDirectory() {
    var registration = reg(acceptedStreamSessionIn(store));
    var segmentData = "data".getBytes();

    assertThatThrownBy(() -> store.storeSegment(registration, "../../escaped.m4s", segmentData))
        .isInstanceOf(InvalidSegmentPathException.class);
  }

  @Test
  @DisplayName(
      "Should store a variant's segment in a folder named by the variant's label when the segment"
          + " is published")
  void shouldStoreVariantsSegmentInFolderNamedByVariantsLabelWhenSegmentIsPublished() {
    var sessionId = acceptedStreamSessionIn(store);
    var segmentData = "720p segment".getBytes();

    store.storeSegment(reg(sessionId), VARIANT_MEDIA_SEGMENT, segmentData);

    assertThat(sessionFolder().resolve("720p").resolve("segment0.m4s"))
        .isRegularFile()
        .hasBinaryContent(segmentData);
    assertThat(StoredSegments.bytes(store, sessionId, VARIANT_MEDIA_SEGMENT))
        .isEqualTo(segmentData);
  }

  @Test
  @DisplayName(
      "Should store an audio rendition's segment in folders named by its stream index when the"
          + " segment is published")
  void shouldStoreARenditionsSegmentInFoldersNamedByItsStreamIndexWhenTheSegmentIsPublished() {
    var sessionId = acceptedStreamSessionIn(store);
    var segmentData = "moof mdat of the 5.1 track".getBytes();

    store.storeSegment(reg(sessionId), "audio/2/segment0.m4s", segmentData);

    assertThat(sessionFolder().resolve("audio").resolve("2").resolve("segment0.m4s"))
        .isRegularFile()
        .hasBinaryContent(segmentData);
  }

  private Path sessionFolder() {
    return StreamSessionFolders.onlyIn(tempDir);
  }

  private static List<String> entryNames(Path folder) throws IOException {
    try (var entries = Files.list(folder)) {
      return entries.map(entry -> entry.getFileName().toString()).toList();
    }
  }
}
