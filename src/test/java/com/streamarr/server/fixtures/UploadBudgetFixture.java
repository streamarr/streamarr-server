package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.UploadBudgetCause;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.services.streaming.playlist.UploadBudget;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;

public final class UploadBudgetFixture {

  /** The default: no upload budget bounds a playlist, and no stream session counts. */
  public static final UploadBudget OFF = new Off();

  private UploadBudgetFixture() {}

  /** A budget that leaves every variant above this one out when a stream session is created. */
  public static UploadBudget keepingAtMost(String variantLabel) {
    return new Off() {
      @Override
      public String topKeptVariant(StreamSession session) {
        return variantLabel;
      }
    };
  }

  /** A budget of 11 Mb/s that no copy fits, while every variant of an encode does. */
  public static UploadBudget replacingEveryCopy() {
    return replacingEveryCopy(() -> {});
  }

  /** As {@link #replacingEveryCopy()}, with what happens just before the encode starts. */
  public static UploadBudget replacingEveryCopy(Runnable beforeTheEncodeStarts) {
    return new Off() {
      @Override
      public Optional<UploadBudgetCause> exceededBy(StreamSession session) {
        return Optional.of(new UploadBudgetCause(11));
      }

      @Override
      public boolean countsLess(StreamSession encode, StreamSession copy) {
        beforeTheEncodeStarts.run();
        return true;
      }
    };
  }

  private static class Off implements UploadBudget {

    @Override
    public Set<String> withholdFromPlaylist(StreamSession session) {
      return Set.of();
    }

    @Override
    public String topKeptVariant(StreamSession session) {
      return firstListedVariant(session);
    }

    @Override
    public Optional<UploadBudgetCause> exceededBy(StreamSession session) {
      return Optional.empty();
    }

    @Override
    public boolean countsLess(StreamSession encode, StreamSession copy) {
      return false;
    }

    @Override
    public UploadBudgetUse useOf(StreamSession session) {
      return UploadBudgetUse.BUDGET_OFF;
    }

    @Override
    public OptionalLong countedBitrate(UUID playbackSessionId) {
      return OptionalLong.empty();
    }
  }
}
