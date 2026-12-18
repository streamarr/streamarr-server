package com.streamarr.server.services.filepath;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Filepath Codec Tests")
class FilepathCodecTest {

  @Test
  @DisplayName("Should encode to file URI when given absolute path")
  void shouldEncodeToFileUriWhenGivenAbsolutePath() {
    var encoded = FilepathCodec.encode(Path.of("/media/movie.mkv"));

    assertThat(encoded).isEqualTo("file:///media/movie.mkv");
  }

  @Test
  @DisplayName("Should decode back to original path when given file URI")
  void shouldDecodeBackToOriginalPathWhenGivenFileUri() {
    var path = FilepathCodec.decode("file:///media/movie.mkv");

    assertThat(path).isEqualTo(Path.of("/media/movie.mkv"));
  }

  @Test
  @DisplayName("Should preserve non-ASCII characters when roundtripping through codec")
  void shouldPreserveNonAsciiCharactersWhenRoundtrippingThroughCodec() throws IOException {
    try (FileSystem jimfs = Jimfs.newFileSystem(Configuration.unix())) {
      var dir = jimfs.getPath("/media");
      Files.createDirectories(dir);
      var originalPath = dir.resolve("Alien\u00B3 (1992).mkv");
      Files.createFile(originalPath);

      var encoded = FilepathCodec.encode(originalPath);
      var decoded = FilepathCodec.decode(jimfs, encoded);

      assertThat(decoded).isEqualTo(originalPath);
    }
  }

  @Test
  @DisplayName("Should produce percent-encoded URI when encoding path with spaces")
  void shouldProducePercentEncodedUriWhenEncodingPathWithSpaces() {
    var encoded = FilepathCodec.encode(Path.of("/media/My Movies"));

    assertThat(encoded).isEqualTo("file:///media/My%20Movies");
  }

  @Test
  @DisplayName("Should decode file URI when using Jimfs filesystem")
  void shouldDecodeFileUriWhenUsingJimfsFilesystem() throws IOException {
    try (FileSystem jimfs = Jimfs.newFileSystem(Configuration.unix())) {
      var decoded = FilepathCodec.decode(jimfs, "file:///some/path");

      assertThat(decoded.getFileSystem()).isSameAs(jimfs);
      assertThat(decoded).isEqualTo(jimfs.getPath("/some/path"));
    }
  }

  @Test
  @DisplayName("Should decode with installed filesystem provider when given provider URI")
  void shouldDecodeWithInstalledFileSystemProviderWhenGivenProviderUri() {
    var filepathUri = "jrt:/java.base/java/lang/Object.class";

    assertThat(FilepathCodec.pathOf(filepathUri)).isEqualTo("/java.base/java/lang/Object.class");
    assertThat(FilepathCodec.decode(filepathUri)).isEqualTo(Path.of(URI.create(filepathUri)));
  }

  @Test
  @DisplayName("Should read and decode file URI when scheme uses mixed case")
  void shouldReadAndDecodeFileUriWhenSchemeUsesMixedCase() {
    var filepathUri = "FiLe:///media/Caf%C3%A9%20Meridian.mkv";

    assertThat(FilepathCodec.pathOf(filepathUri)).isEqualTo("/media/Café Meridian.mkv");
    assertThat(FilepathCodec.decode(filepathUri)).isEqualTo(Path.of("/media/Café Meridian.mkv"));
  }

  @Test
  @DisplayName("Should read and decode provider URI when scheme uses mixed case")
  void shouldReadAndDecodeProviderUriWhenSchemeUsesMixedCase() {
    var filepathUri = "JrT:/java.base/java/lang/Object.class";

    assertThat(FilepathCodec.pathOf(filepathUri)).isEqualTo("/java.base/java/lang/Object.class");
    assertThat(FilepathCodec.decode(filepathUri)).isEqualTo(Path.of(URI.create(filepathUri)));
  }

  @Test
  @DisplayName("Should decode filename as UTF-8 when platform charset would mangle the path")
  void shouldDecodeFilenameAsUtf8WhenPlatformCharsetWouldMangleThePath() {
    var filenameOnDisk = "Café Meridian (2006) - [BLURAY-1080p][DTS 5.1].mkv";
    var whatPathToStringYieldsUnderAnAsciiLocale =
        new String(filenameOnDisk.getBytes(StandardCharsets.UTF_8), StandardCharsets.US_ASCII);

    var filenameFromUri =
        FilepathCodec.filenameOf(
            "file:///media/movies/"
                + "Caf%C3%A9%20Meridian%20(2006)%20-%20%5BBLURAY-1080p%5D%5BDTS%205.1%5D.mkv");

    assertThat(filenameFromUri)
        .isEqualTo(filenameOnDisk)
        .isNotEqualTo(whatPathToStringYieldsUnderAnAsciiLocale);
  }

  @Test
  @DisplayName("Should extract filename when given URI encoded from a non-ASCII path")
  void shouldExtractFilenameWhenGivenUriEncodedFromNonAsciiPath() throws IOException {
    try (FileSystem jimfs = Jimfs.newFileSystem(Configuration.unix())) {
      var path = jimfs.getPath("/media/movies/Harbor³ (1992).mkv");

      assertThat(FilepathCodec.filenameOf(FilepathCodec.encode(path)))
          .isEqualTo("Harbor³ (1992).mkv");
    }
  }

  @Test
  @DisplayName("Should extract final segment when URI denotes a directory with a trailing slash")
  void shouldExtractFinalSegmentWhenUriDenotesDirectoryWithTrailingSlash() {
    assertThat(FilepathCodec.filenameOf("file:///media/Caf%C3%A9%20Meridian%20(2001)/"))
        .isEqualTo("Café Meridian (2001)");
  }

  @Test
  @DisplayName("Should decode the containing directory name when given a filepath URI")
  void shouldDecodeContainingDirectoryNameWhenGivenFilepathUri() {
    assertThat(
            FilepathCodec.parentNameOf(
                "file:///media/movies/Caf%C3%A9%20Meridian%20(2006)/movie.mkv"))
        .contains("Café Meridian (2006)");
  }

  @Test
  @DisplayName("Should decode the grandparent directory name when given a filepath URI")
  void shouldDecodeGrandparentDirectoryNameWhenGivenFilepathUri() {
    assertThat(
            FilepathCodec.grandparentNameOf(
                "file:///media/Lumi%C3%A8re%20Harbor%20(2001)/S%C3%A6son%203/episode.mkv"))
        .contains("Lumière Harbor (2001)");
  }

  @Test
  @DisplayName("Should return no parent name when the file sits at the filesystem root")
  void shouldReturnNoParentNameWhenFileSitsAtFilesystemRoot() {
    assertThat(FilepathCodec.parentNameOf("file:///movie.mkv")).isEmpty();
  }

  @Test
  @DisplayName("Should return no grandparent name when nothing sits two directories above")
  void shouldReturnNoGrandparentNameWhenNothingSitsTwoDirectoriesAbove() {
    assertThat(FilepathCodec.grandparentNameOf("file:///media/movie.mkv")).isEmpty();
  }

  @Test
  @DisplayName("Should ignore a trailing slash when naming the containing directory")
  void shouldIgnoreTrailingSlashWhenNamingContainingDirectory() {
    assertThat(FilepathCodec.parentNameOf("file:///media/movies/Caf%C3%A9%20Meridian%20(2001)/"))
        .contains("movies");
  }

  @Test
  @DisplayName("Should decode the whole path as UTF-8 when given a filepath URI")
  void shouldDecodeWholePathAsUtf8WhenGivenFilepathUri() {
    assertThat(FilepathCodec.pathOf("file:///media/Caf%C3%A9%20Meridian%20(2006)/movie.mkv"))
        .isEqualTo("/media/Café Meridian (2006)/movie.mkv");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/library/sample.mkv",
        "/media/Café Meridian (2006)/sample.mkv",
        "C:/Media/Café Meridian.mkv",
        "C:\\Media\\Café Meridian.mkv",
        "Copper:Lantern.mkv",
        "jar:file:///tmp/archive.zip!/sample.mkv"
      })
  @DisplayName("Should reject noncanonical filepath across text and filesystem views")
  void shouldRejectNoncanonicalFilepathAcrossTextAndFilesystemViews(String filepath) {
    assertThatThrownBy(() -> FilepathCodec.pathOf(filepath))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(filepath);
    assertThatThrownBy(() -> FilepathCodec.decode(filepath))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(filepath);
  }

  @Test
  @DisplayName("Should reject unsupported URI scheme when reading path text")
  void shouldRejectUnsupportedUriSchemeWhenReadingPathText() {
    var filepathUri = "https://example.test/Movies/Caf%C3%A9%20Meridian.mkv";

    assertThatThrownBy(() -> FilepathCodec.pathOf(filepathUri))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(filepathUri);
  }

  @Test
  @DisplayName("Should reject unsupported URI scheme when decoding to path")
  void shouldRejectUnsupportedUriSchemeWhenDecodingToPath() {
    var filepathUri = "https://example.test/Movies/Caf%C3%A9%20Meridian.mkv";

    assertThatThrownBy(() -> FilepathCodec.decode(filepathUri))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(filepathUri);
  }

  @Test
  @DisplayName("Should reject filepath URI when it has no final segment")
  void shouldRejectFilepathUriWhenItHasNoFinalSegment() {
    assertThatThrownBy(() -> FilepathCodec.filenameOf("file:///"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("file:///");
  }

  @Test
  @DisplayName("Should reject malformed file URI when it contains an unescaped space")
  void shouldRejectMalformedFileUriWhenItContainsUnescapedSpace() {
    assertThatThrownBy(() -> FilepathCodec.filenameOf("file:///media/My Movies/movie.mkv"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("file:///media/My Movies/movie.mkv");
  }

  @Test
  @DisplayName("Should reject filepath URI when it contains a query")
  void shouldRejectFilepathUriWhenItContainsQuery() {
    assertThatThrownBy(() -> FilepathCodec.filenameOf("file:///media/movie.mkv?download=true"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("file:///media/movie.mkv?download=true");
  }

  @Test
  @DisplayName("Should reject filepath URI when it contains a fragment")
  void shouldRejectFilepathUriWhenItContainsFragment() {
    assertThatThrownBy(() -> FilepathCodec.filenameOf("file:///media/movie#1.mkv"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("file:///media/movie#1.mkv");
  }

  @Test
  @DisplayName("Should reject file URI when it is opaque")
  void shouldRejectFileUriWhenItIsOpaque() {
    assertThatThrownBy(() -> FilepathCodec.filenameOf("file:movie.mkv"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("file:movie.mkv");
  }

  @Test
  @DisplayName("Should reject file URI when it has an authority")
  void shouldRejectFileUriWhenItHasAnAuthority() {
    var filepathUri = "file://localhost/media/movie.mkv";

    assertThatThrownBy(() -> FilepathCodec.pathOf(filepathUri))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(filepathUri);
    assertThatThrownBy(() -> FilepathCodec.decode(filepathUri))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(filepathUri);
  }

  @Test
  @DisplayName("Should reject malformed file URI when decoding to a path")
  void shouldRejectMalformedFileUriWhenDecodingToPath() {
    assertThatThrownBy(() -> FilepathCodec.decode("file:///media/My Movies/movie.mkv"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("file:///media/My Movies/movie.mkv");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "file:///media/movie.mkv?download=true",
        "file:///media/movie#1.mkv",
        "file:movie.mkv"
      })
  @DisplayName("Should reject structurally invalid file URI when decoding to path")
  void shouldRejectStructurallyInvalidFileUriWhenDecodingToPath(String filepathUri) {
    assertThatThrownBy(() -> FilepathCodec.decode(filepathUri))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(filepathUri);
  }

  @Test
  @DisplayName("Should reject filepath URI when percent-encoded bytes are not valid UTF-8")
  void shouldRejectFilepathUriWhenPercentEncodedBytesAreNotValidUtf8() {
    assertThatThrownBy(() -> FilepathCodec.filenameOf("file:///media/caf%E9.mkv"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("file:///media/caf%E9.mkv");
  }

  @Test
  @DisplayName("Should preserve non-UTF-8 bytes when decoding filepath URI to a path")
  void shouldPreserveNonUtf8BytesWhenDecodingFilepathUriToPath() {
    var filepathUri = "file:///media/caf%E9.mkv";

    var path = FilepathCodec.decode(filepathUri);

    assertThat(path).isEqualTo(Path.of(URI.create(filepathUri)));
  }

  @Test
  @DisplayName("Should name the encoded path when decoding path bytes that are not UTF-8")
  void shouldNameTheEncodedPathWhenDecodingPathBytesThatAreNotUtf8() {
    var pathBytes = "/media/caf\u00e9.mkv".getBytes(StandardCharsets.ISO_8859_1);

    var path = FilepathCodec.decodePathBytes(pathBytes);

    assertThat(FilepathCodec.encode(path)).isEqualTo("file:///media/caf%E9.mkv");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "/media/movie.mkv",
        "/media/100% Legit + Bonus #1?.mkv",
        "/media/Caf\u00e9 Meridian (2006)/Caf\u00e9 Meridian (2006).mkv",
        "/media/~tilde_under-score.mkv",
        "/"
      })
  @DisplayName("Should give back the same bytes when path bytes roundtrip through a filepath URI")
  void shouldGiveBackTheSameBytesWhenPathBytesRoundtripThroughAFilepathUri(String path) {
    var pathBytes = path.getBytes(StandardCharsets.UTF_8);

    var filepathUri = FilepathCodec.encode(FilepathCodec.decodePathBytes(pathBytes));

    assertThat(FilepathCodec.pathBytesOf(filepathUri)).isEqualTo(pathBytes);
  }

  @Test
  @DisplayName("Should give the raw bytes when the filepath URI holds bytes that are not UTF-8")
  void shouldGiveTheRawBytesWhenTheFilepathUriHoldsBytesThatAreNotUtf8() {
    assertThat(FilepathCodec.pathBytesOf("file:///media/caf%E9.mkv"))
        .isEqualTo("/media/caf\u00e9.mkv".getBytes(StandardCharsets.ISO_8859_1));
  }

  @Test
  @DisplayName(
      "Should give the folder's bytes without a trailing separator when the URI names a folder")
  void shouldGiveTheFoldersBytesWithoutATrailingSeparatorWhenTheUriNamesAFolder() {
    assertThat(FilepathCodec.pathBytesOf("file:///media/movies/"))
        .isEqualTo("/media/movies".getBytes(StandardCharsets.US_ASCII));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "media/movie.mkv", "/media/\u0000.mkv"})
  @DisplayName("Should reject path bytes when they name no absolute path")
  void shouldRejectPathBytesWhenTheyNameNoAbsolutePath(String path) {
    var pathBytes = path.getBytes(StandardCharsets.UTF_8);

    assertThatThrownBy(() -> FilepathCodec.decodePathBytes(pathBytes))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  @DisplayName("Should roundtrip percent, plus, and hash characters when using filepath URI")
  void shouldRoundtripPercentPlusAndHashCharactersWhenUsingFilepathUri() {
    var filename = "100% Legit + Bonus #1.mkv";

    assertThat(FilepathCodec.filenameOf(FilepathCodec.encode(Path.of("/media", filename))))
        .isEqualTo(filename);
  }

  @Test
  @DisplayName("Should return the path below the root when the root is the filesystem root")
  void shouldReturnPathBelowRootWhenRootIsFilesystemRoot() {
    var relativePath =
        FilepathCodec.relativePathOf(Path.of("/"), Path.of("/media/Café Meridian (2006).mkv"));

    assertThat(relativePath).isEqualTo("media/Café Meridian (2006).mkv");
  }

  @ParameterizedTest
  @ValueSource(strings = {"/media/movies", "/media/movies-extra/film.mkv", "/media/film.mkv"})
  @DisplayName("Should reject deriving a relative path when the path is not below the root")
  void shouldRejectDerivingRelativePathWhenPathIsNotBelowRoot(String path) {
    var root = Path.of("/media/movies");
    var candidate = Path.of(path);

    assertThatThrownBy(() -> FilepathCodec.relativePathOf(root, candidate))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage("Path is not below its root");
  }

  // Path.toUri() ends an existing directory with '/', so the root's text then matches the prefix.
  @Test
  @DisplayName(
      "Should reject deriving a relative path when the path is its existing root directory")
  void shouldRejectDerivingRelativePathWhenPathIsItsExistingRootDirectory(@TempDir Path root) {
    assertThatThrownBy(() -> FilepathCodec.relativePathOf(root, root))
        .isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessage("Path is not below its root");
  }

  @Test
  @DisplayName(
      "Should encode a soft link to a folder without a trailing separator when encoding an entry")
  void shouldEncodeASoftLinkToAFolderWithoutATrailingSeparatorWhenEncodingAnEntry(
      @TempDir Path root) throws IOException {
    var target = Files.createDirectory(root.resolve("target"));
    var link = Files.createSymbolicLink(root.resolve("Linked Folder"), target);
    var withTarget = FilepathCodec.encodeEntry(link);
    Files.delete(target);

    var withoutTarget = FilepathCodec.encodeEntry(link);

    assertThat(withTarget).isEqualTo(withoutTarget).endsWith("/Linked%20Folder");
    assertThat(FilepathCodec.decode(withTarget)).isEqualTo(link.toAbsolutePath());
  }

  @Test
  @DisplayName("Should encode a file entry as encode does when the entry is a regular file")
  void shouldEncodeAFileEntryAsEncodeDoesWhenTheEntryIsARegularFile(@TempDir Path root)
      throws IOException {
    var file = Files.createFile(root.resolve("Movie (2001).mkv"));

    assertThat(FilepathCodec.encodeEntry(file)).isEqualTo(FilepathCodec.encode(file));
  }
}
