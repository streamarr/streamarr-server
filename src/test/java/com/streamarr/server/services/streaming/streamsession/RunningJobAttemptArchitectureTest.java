package com.streamarr.server.services.streaming.streamsession;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.server.domain.streaming.RunningJobAttempt;
import com.streamarr.server.domain.streaming.StreamSession;
import com.streamarr.server.domain.streaming.TranscodeHandle;
import com.tngtech.archunit.core.domain.AccessTarget;
import com.tngtech.archunit.core.domain.AccessTarget.CodeUnitAccessTarget;
import com.tngtech.archunit.core.domain.AccessTarget.FieldAccessTarget;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Running Job Attempt Architecture Tests")
@AnalyzeClasses(
    packages = "com.streamarr.server",
    importOptions = ImportOption.DoNotIncludeTests.class)
class RunningJobAttemptArchitectureTest {

  // Only its own package can name this class.
  private static final Class<?> OWNERS = StreamSession.class.getSuperclass();
  private static final Set<String> QUESTIONS = Set.of("handle", "hasStored");

  // The five steps that change a variant's running job attempt or its status, and the upload that
  // reports a stored media segment.
  private static final Set<Call> REPORTS =
      Set.of(
          new Call(VariantDispatcher.class, "install", "installAcceptedAttempt"),
          new Call(VariantLifecycle.class, "exhaust", "markFailed"),
          new Call(VariantLifecycle.class, "retire", "removeIfCurrent"),
          new Call(ProducerLifecycleService.class, "doSuspend", "suspendActiveVariants"),
          new Call(ProducerLifecycleService.class, "keepSuspended", "keepSuspended"),
          new Call(
              MediaSegmentPublicationListener.class,
              "onMediaSegmentPublished",
              "mediaSegmentStored"));

  // What may touch the maps that name every variant's owner or job attempt.
  private static final Set<Call> LOOKUPS =
      Set.of(
          new Call(OWNERS, "<init>", "owners"),
          new Call(OWNERS, "runningJobAttempt", "owners"),
          new Call(OWNERS, "<init>", "readOnlyHandles"),
          new Call(OWNERS, "getVariantHandles", "readOnlyHandles"));

  @ArchTest
  static final ArchRule onlyTheseStepsChangeARunningJobAttempt =
      noClasses()
          .that()
          .doNotBelongToAnyOf(StreamSession.class, RunningJobAttempt.class)
          .should()
          .accessTargetWhere(
              describe(
                  "changes a variant's running job attempt",
                  access ->
                      changes(access.getTarget())
                          && !access.getOriginOwner().isEquivalentTo(OWNERS)
                          && !REPORTS.contains(Call.of(access))))
          .orShould()
          .accessTargetWhere(
              describe(
                  "reaches every variant's job attempt",
                  access ->
                      namesEveryVariant(access.getTarget()) && !LOOKUPS.contains(Call.of(access))))
          .because("one owner for each variant holds its running job attempt");

  // A method that returns nothing answers no question.
  @ArchTest
  static final ArchRule thePauseDecisionsAnswerNoQuestion =
      methods()
          .that()
          .areDeclaredIn(JobAttemptPauser.class)
          .and()
          .areNotPrivate()
          .and()
          .doNotHaveName("builder")
          .should()
          .haveRawReturnType(void.class)
          .because("the owner of a job attempt answers what the job attempt has stored");

  @ParameterizedTest
  @ValueSource(
      classes = {
        TellsTheOwner.class,
        TellsTheOwnerByReference.class,
        SetsTheHandle.class,
        SuspendsTheStreamSession.class
      })
  @DisplayName(
      "Should reject a change of a running job attempt when no step of the lifecycle makes it")
  void shouldRejectAChangeOfARunningJobAttemptWhenNoStepOfTheLifecycleMakesIt(Class<?> outsider) {
    assertThat(violationsOf(outsider)).singleElement().asString().contains(outsider.getName());
  }

  @Test
  @DisplayName(
      "Should reject a change of all running job attempts at once when a class holds their map")
  void shouldRejectAChangeOfAllRunningJobAttemptsAtOnceWhenAClassHoldsTheirMap() {
    assertThat(violationsOf(ForgetsEveryVariant.class))
        .anySatisfy(violation -> assertThat(violation).contains("ForgetsEveryVariant.forget()"));
  }

  @Test
  @DisplayName("Should allow every question about a running job attempt when any class asks it")
  void shouldAllowEveryQuestionAboutARunningJobAttemptWhenAnyClassAsksIt() {
    assertThat(violationsOf(Asks.class)).isEmpty();
  }

  private static boolean changes(AccessTarget target) {
    return target instanceof CodeUnitAccessTarget codeUnit
        && codeUnit.resolveMember().filter(RunningJobAttemptArchitectureTest::changes).isPresent();
  }

  // Every method of the owner that others can call and that is no question changes the job attempt.
  // So does every method of the stream session or of its job attempts that calls one.
  private static boolean changes(JavaCodeUnit method) {
    if (method.getOwner().isEquivalentTo(RunningJobAttempt.class)) {
      return !method.isConstructor()
          && !method.getModifiers().contains(JavaModifier.PRIVATE)
          && !QUESTIONS.contains(method.getName());
    }

    return (method.getOwner().isEquivalentTo(StreamSession.class)
            || method.getOwner().isEquivalentTo(OWNERS))
        && method.getAccessesFromSelf().stream().anyMatch(access -> changes(access.getTarget()));
  }

  private static boolean namesEveryVariant(AccessTarget target) {
    return target instanceof FieldAccessTarget field
        && field.getRawType().isAssignableTo(Map.class)
        && field
            .resolveMember()
            .filter(map ->
                map.getAllInvolvedRawTypes().stream()
                    .anyMatch(type ->
                        type.isEquivalentTo(TranscodeHandle.class)
                            || type.isEquivalentTo(RunningJobAttempt.class)))
            .isPresent();
  }

  private static List<String> violationsOf(Class<?> sample) {
    var classes =
        new ClassFileImporter()
            .importClasses(sample, StreamSession.class, OWNERS, RunningJobAttempt.class);
    return onlyTheseStepsChangeARunningJobAttempt.evaluate(classes).getFailureReport().getDetails();
  }

  private record Call(String caller, String method, String target) {
    Call(Class<?> caller, String method, String target) {
      this(caller.getName(), method, target);
    }

    static Call of(JavaAccess<?> access) {
      return new Call(
          access.getOriginOwner().getName(),
          access.getOrigin().getName(),
          access.getTarget().getName());
    }
  }

  private record TellsTheOwner(StreamSession session) {
    boolean stop(UUID attemptId) {
      return session.runningJobAttempt("480p").removeIfCurrent(attemptId);
    }
  }

  private record TellsTheOwnerByReference(RunningJobAttempt owner) {
    Consumer<TranscodeHandle> suspend() {
      return owner::keepSuspended;
    }
  }

  private record SetsTheHandle(StreamSession session) {
    void start(TranscodeHandle handle) {
      session.setHandle(handle);
    }
  }

  private record SuspendsTheStreamSession(StreamSession session) {
    void suspend() {
      session.suspendActiveVariants();
    }
  }

  private static final class ForgetsEveryVariant {

    private final Map<String, TranscodeHandle> handles = new ConcurrentHashMap<>();

    void forget() {
      handles.clear();
    }
  }

  private record Asks(StreamSession session) {
    Optional<TranscodeHandle> ask(String variantLabel) {
      return session
          .runningJobAttempt(variantLabel)
          .handle()
          .filter(_ -> session.runningJobAttempt(variantLabel).hasStored(0))
          .or(() -> session.getVariantHandle(variantLabel));
    }
  }
}
