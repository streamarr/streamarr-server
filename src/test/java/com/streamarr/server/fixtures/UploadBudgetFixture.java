package com.streamarr.server.fixtures;

import static com.streamarr.server.fixtures.StreamSessionFixture.firstListedVariant;

import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.UploadBudgetUse;
import com.streamarr.server.services.streaming.playlist.UploadBudget;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;

public final class UploadBudgetFixture {

  /** The default: no upload budget bounds a playlist, and no stream session counts. */
  public static final UploadBudget OFF =
      new UploadBudget() {
        @Override
        public Set<String> withholdFromPlaylist(StreamSession session) {
          return Set.of();
        }

        @Override
        public String topKeptVariant(StreamSession session) {
          return firstListedVariant(session);
        }

        @Override
        public boolean exceedsTheRemainingShare(StreamSession session) {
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
      };

  private UploadBudgetFixture() {}
}
