package com.streamarr.server.fakes;

import com.streamarr.server.domain.streaming.PlaybackAuthority;
import com.streamarr.server.services.auth.AuthenticatedIdentity;
import com.streamarr.server.services.streaming.PlaybackAuthorityDecision;
import com.streamarr.server.services.streaming.PlaybackAuthorityGate;

public class FakePlaybackAuthorityGate implements PlaybackAuthorityGate {

  private PlaybackAuthorityDecision decision = PlaybackAuthorityDecision.ALLOWED;
  private RuntimeException failure;
  private Runnable duringNextCheck;
  private Runnable afterNextAnswer;

  @Override
  public PlaybackAuthorityDecision decide(
      AuthenticatedIdentity identity, PlaybackAuthority authority) {
    if (duringNextCheck != null) {
      var action = duringNextCheck;
      duringNextCheck = null;
      action.run();
    }
    if (failure != null) {
      throw failure;
    }

    var answer = decision;
    if (afterNextAnswer != null) {
      var action = afterNextAnswer;
      afterNextAnswer = null;
      action.run();
    }

    return answer;
  }

  /**
   * Runs {@code action} inside the next authority check. Callers use this to land an interleaving
   * precisely between a caller's registry read and its write-back.
   */
  public void onNextCheck(Runnable action) {
    duringNextCheck = action;
  }

  /**
   * Runs {@code action} once the next check has its answer, before its caller receives it, as when
   * the account changes just after the check read it.
   */
  public void afterNextAnswer(Runnable action) {
    afterNextAnswer = action;
  }

  public void allow() {
    decision = PlaybackAuthorityDecision.ALLOWED;
    failure = null;
  }

  public void deny() {
    decision = PlaybackAuthorityDecision.DENIED;
  }

  public void cannotDecide() {
    decision = PlaybackAuthorityDecision.UNAVAILABLE;
  }

  public void failWith(RuntimeException failure) {
    this.failure = failure;
  }
}
