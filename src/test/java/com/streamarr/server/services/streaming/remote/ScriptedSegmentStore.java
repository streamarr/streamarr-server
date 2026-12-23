package com.streamarr.server.services.streaming.remote;

import com.streamarr.server.domain.streaming.StreamSessionRegistration;
import com.streamarr.server.fakes.FakeSegmentStore;
import com.streamarr.server.fakes.ForwardingPreparedSegment;
import com.streamarr.server.services.streaming.SegmentPublication;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Supplier;

/** A fake segment store whose next prepared segments publish as the test scripts them. */
final class ScriptedSegmentStore extends FakeSegmentStore {

  private final Queue<Supplier<SegmentPublication>> publications = new ConcurrentLinkedQueue<>();

  /** The next segment that an upload prepares publishes through this instead of the store. */
  void publishNextAs(Supplier<SegmentPublication> publication) {
    publications.add(publication);
  }

  @Override
  public PreparedSegment prepareSegment(
      StreamSessionRegistration registration, String segmentName) {
    var prepared = super.prepareSegment(registration, segmentName);
    var scripted = publications.poll();
    if (scripted == null) {
      return prepared;
    }

    return new ForwardingPreparedSegment(prepared) {
      @Override
      public SegmentPublication publish() {
        return scripted.get();
      }
    };
  }
}
