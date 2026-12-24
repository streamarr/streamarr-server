package com.streamarr.server.services.library;

import com.streamarr.server.domain.media.MediaFile;
import com.streamarr.server.domain.media.MediaFileStatus;
import com.streamarr.server.domain.pagination.Position;
import com.streamarr.server.domain.pagination.SortDirection;
import com.streamarr.server.fixtures.LibraryFixtureCreator;
import com.streamarr.server.repositories.LibraryRepository;
import com.streamarr.server.repositories.media.MediaFileRepository;
import com.streamarr.server.services.pagination.ListPage;
import com.streamarr.server.services.pagination.PageRequest;
import com.streamarr.server.support.AuthTestSupport;
import com.streamarr.server.support.PagedListContract;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;

@Tag("IntegrationTest")
@DisplayName("Unlisted episode file paging")
class UnlistedEpisodeFilesPagedListIT
    extends PagedListContract<MediaFile, UnlistedEpisodeFilesPagedListIT.Scope> {

  @Autowired private LibraryAdministrationService administration;
  @Autowired private LibraryRepository libraries;
  @Autowired private MediaFileRepository files;
  @Autowired private AuthTestSupport auth;

  record Scope(AuthTestSupport.TestIdentity admin, UUID library, UUID otherLibrary) {}

  @Override
  protected Scope createScope() {
    var library = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary()).getId();
    var other = libraries.saveAndFlush(LibraryFixtureCreator.buildFakeSeriesLibrary()).getId();
    files.saveAndFlush(fileIn(library, "listed").status(MediaFileStatus.MATCHED).build());
    files.saveAndFlush(fileIn(other, "outside").build());
    return new Scope(auth.createAdminIdentity(), library, other);
  }

  @Override
  protected void deleteScope(Scope scope) {
    files.deleteAll(files.findByLibraryId(scope.library()));
    files.deleteAll(files.findByLibraryId(scope.otherLibrary()));
    libraries.deleteById(scope.library());
    libraries.deleteById(scope.otherLibrary());
    auth.deleteIdentity(scope.admin());
  }

  @Override
  protected UUID add(Scope scope, int rank) {
    return files.saveAndFlush(fileIn(scope.library(), "%03d".formatted(rank)).build()).getId();
  }

  private static MediaFile.MediaFileBuilder<?, ?> fileIn(UUID library, String name) {
    return MediaFile.builder()
        .libraryId(library)
        .status(MediaFileStatus.EPISODE_NOT_LISTED)
        .filename(name + ".mkv")
        .filepathUri("file:///" + library + "/" + name + ".mkv");
  }

  @Override
  protected void remove(Scope scope, UUID item) {
    var file = files.findById(item).orElseThrow();
    file.setStatus(MediaFileStatus.MATCHED);
    files.saveAndFlush(file);
  }

  @Override
  protected ListPage<MediaFile> page(Scope scope, PageRequest request) {
    return administration.unlistedEpisodeFiles(
        auth.identityOf(scope.admin()), scope.library(), request);
  }

  @Override
  protected UUID idOf(MediaFile file) {
    return file.getId();
  }

  @Override
  protected SortDirection tieDirection() {
    return SortDirection.ASC;
  }

  @Override
  protected boolean sortValuesCanTie() {
    return false;
  }

  @Override
  protected Optional<Position> positionBeforeArrangedItems(Scope scope) {
    return Optional.empty();
  }

  @Override
  protected Optional<Position> positionAfterArrangedItems(Scope scope) {
    return Optional.empty();
  }
}
