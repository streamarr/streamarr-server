package com.streamarr.server.fakes;

import com.streamarr.server.domain.AlphabetLetter;
import com.streamarr.server.domain.LibraryMetadata;
import com.streamarr.server.domain.media.ContentRating;
import com.streamarr.server.domain.visibility.CertifiedItemCount;
import com.streamarr.server.domain.visibility.ContentVisibilityPolicy;
import com.streamarr.server.repositories.VisibleItemCountRepository;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/** Counts the titles that a test stores in it, as if every Library held them. */
public final class FakeVisibleItemCountRepository implements VisibleItemCountRepository {

  private record Title(AlphabetLetter letter, List<ContentRating> certifications) {}

  private final List<Title> titles = new ArrayList<>();
  private Runnable afterNextRead = () -> {};
  private RuntimeException failure;

  public void add(AlphabetLetter letter, String usRating) {
    titles.add(new Title(letter, List.of(new ContentRating("MPAA", usRating, "US"))));
  }

  public void removeLast() {
    titles.removeLast();
  }

  public void clear() {
    titles.clear();
    afterNextRead = () -> {};
    failure = null;
  }

  /** Runs once after the next read, as a write that commits right behind it. */
  public void afterNextRead(Runnable write) {
    afterNextRead = write;
  }

  public void failWith(RuntimeException failure) {
    this.failure = failure;
  }

  @Override
  public List<LibraryMetadata> countByLetter(
      Collection<UUID> libraryIds, ContentVisibilityPolicy visibility) {
    var counts =
        read().stream()
            .filter(title -> visibility.shows(title.certifications()))
            .collect(Collectors.groupingBy(Title::letter, Collectors.summingInt(_ -> 1)));
    return libraryIds.stream()
        .flatMap(libraryId ->
            counts.entrySet().stream()
                .map(counted ->
                    LibraryMetadata.builder()
                        .libraryId(libraryId)
                        .letter(counted.getKey())
                        .itemCount(counted.getValue())
                        .build()))
        .toList();
  }

  @Override
  public List<CertifiedItemCount> countByLetterAndCertification(UUID libraryId) {
    return read().stream()
        .collect(Collectors.groupingBy(title -> title, Collectors.summingInt(_ -> 1)))
        .entrySet()
        .stream()
        .map(counted ->
            new CertifiedItemCount(
                counted.getKey().letter(), counted.getKey().certifications(), counted.getValue()))
        .toList();
  }

  private List<Title> read() {
    if (failure != null) {
      throw failure;
    }

    var read = List.copyOf(titles);
    var write = afterNextRead;
    afterNextRead = () -> {};
    write.run();
    return read;
  }
}
