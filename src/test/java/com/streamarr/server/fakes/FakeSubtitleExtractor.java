package com.streamarr.server.fakes;

import com.streamarr.server.services.subtitle.SubtitleExtractionAttempt;
import com.streamarr.server.services.subtitle.SubtitleExtractionAttemptEnd;
import com.streamarr.server.services.subtitle.SubtitleExtractor;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * Stands in for the workers. Each attempt it takes ends as the answer says, which may first write
 * the attempt's files as the server does when a report arrives. It records every attempt it takes.
 */
public class FakeSubtitleExtractor implements SubtitleExtractor {

  private final List<SubtitleExtractionAttempt> attempts = new CopyOnWriteArrayList<>();
  private volatile boolean freeCapacity = true;
  private volatile Function<SubtitleExtractionAttempt, Optional<SubtitleExtractionAttemptEnd>>
      answer = _ -> Optional.of(new SubtitleExtractionAttemptEnd.EndedWithoutReport());

  public void freeCapacity(boolean free) {
    freeCapacity = free;
  }

  public void answerWith(
      Function<SubtitleExtractionAttempt, Optional<SubtitleExtractionAttemptEnd>> next) {
    answer = next;
  }

  public List<SubtitleExtractionAttempt> attempts() {
    return List.copyOf(attempts);
  }

  @Override
  public boolean hasFreeCapacity() {
    return freeCapacity;
  }

  @Override
  public Optional<SubtitleExtractionAttemptEnd> extract(SubtitleExtractionAttempt attempt) {
    attempts.add(attempt);
    return answer.apply(attempt);
  }
}
