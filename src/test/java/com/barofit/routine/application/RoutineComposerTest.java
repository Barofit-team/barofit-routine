package com.barofit.routine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.barofit.routine.domain.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class RoutineComposerTest {
  private static final UUID USER = UUID.fromString("11111111-2222-3333-4444-555555555555");
  private static final LocalDate DAY = LocalDate.of(2026, 12, 10);

  // 하체 REPS 후보: 초급 4종, 중급 1종, AI 자세 미판별 1종, READY 아님 1종
  private final Exercise squat = exercise("squat", RoutineCategory.LOWER_BODY, Difficulty.BEGINNER);
  private final Exercise bridge =
      exercise("glute-bridge", RoutineCategory.LOWER_BODY, Difficulty.BEGINNER);
  private final Exercise calf =
      exercise("standing-calf-raise", RoutineCategory.LOWER_BODY, Difficulty.BEGINNER);
  private final Exercise split =
      exercise("split-squat", RoutineCategory.LOWER_BODY, Difficulty.BEGINNER);
  private final Exercise lunge =
      exercise("lunge", RoutineCategory.LOWER_BODY, Difficulty.INTERMEDIATE);
  private final Exercise jumpSquat = notRecommendable("jump-squat", RoutineCategory.LOWER_BODY);
  private final Exercise planned = planned("single-leg-squat", RoutineCategory.LOWER_BODY);
  private final Exercise deadBug = exercise("dead-bug", RoutineCategory.CORE, Difficulty.BEGINNER);

  private final List<Exercise> pool =
      List.of(squat, bridge, calf, split, lunge, jumpSquat, planned, deadBug);

  @Test
  void sameUserAndDayAlwaysGetTheSameCombination() {
    Routine template = template(Difficulty.BEGINNER, squat, bridge, calf);
    var first = compose(template, context(DAY, Set.of()));
    var second = compose(template, context(DAY, Set.of()));
    assertThat(ids(first)).isEqualTo(ids(second));
  }

  @Test
  void combinationRotatesAcrossDays() {
    Routine template = template(Difficulty.BEGINNER, squat, bridge, calf);
    Set<List<String>> seen = new HashSet<>();
    for (int i = 0; i < 14; i++)
      seen.add(ids(compose(template, context(DAY.plusDays(i), Set.of()))));
    assertThat(seen).hasSizeGreaterThan(3);
  }

  @Test
  void onlyAiAssessableExercisesWithinTheRoutineDifficultyAreUsed() {
    Routine template = template(Difficulty.BEGINNER, jumpSquat, squat, bridge);
    for (int i = 0; i < 30; i++) {
      var composed = compose(template, context(DAY.plusDays(i), Set.of()));
      assertThat(ids(composed))
          .hasSize(3)
          .doesNotHaveDuplicates()
          .doesNotContain("jump-squat", "single-leg-squat", "lunge", "dead-bug");
    }
  }

  @Test
  void intermediateRoutineMayUseIntermediateExercise() {
    Routine template = template(Difficulty.INTERMEDIATE, squat, bridge, calf);
    Set<String> used = new HashSet<>();
    for (int i = 0; i < 30; i++)
      used.addAll(ids(compose(template, context(DAY.plusDays(i), Set.of()))));
    assertThat(used).contains("lunge");
  }

  @Test
  void recentlyPerformedExercisesArePushedBack() {
    Routine template = template(Difficulty.BEGINNER, squat);
    for (int i = 0; i < 14; i++) {
      var composed =
          compose(
              template,
              context(DAY.plusDays(i), Set.of("squat", "glute-bridge", "standing-calf-raise")));
      assertThat(ids(composed)).containsExactly("split-squat");
    }
  }

  @Test
  void slotIsDroppedWhenNoCandidateRemainsButTooFewExercisesRejectTheRoutine() {
    // 코어 슬롯 후보는 데드버그 하나뿐이다. 두 번째 코어 슬롯은 비고, 하체 2개와 합쳐 3개가 된다.
    Exercise legRaise = notRecommendable("leg-raise-x", RoutineCategory.CORE);
    Routine template = template(Difficulty.BEGINNER, squat, deadBug, legRaise, bridge);
    var composed = compose(template, context(DAY, Set.of()));
    assertThat(ids(composed)).hasSize(3).contains("dead-bug");

    Routine coreOnly = template(Difficulty.BEGINNER, deadBug, legRaise);
    assertThat(RoutineComposer.compose(coreOnly, pool, Set.of(), context(DAY, Set.of()), Set.of()))
        .isEmpty();
  }

  @Test
  void singleExerciseTemplateForFirstWorkoutIsKept() {
    Routine template = template(Difficulty.BEGINNER, squat);
    assertThat(RoutineComposer.compose(template, pool, Set.of(), context(DAY, Set.of()), Set.of()))
        .isPresent();
  }

  @Test
  void unaffectedSlotIsNeverFilledWithDiscomfortAffectedExercise() {
    when(calf.getDiscomfortAreas()).thenReturn(Set.of("LEG_ANKLE"));
    when(split.getDiscomfortAreas()).thenReturn(Set.of("LEG_ANKLE"));
    Routine template = template(Difficulty.BEGINNER, squat, bridge);
    for (int i = 0; i < 30; i++) {
      var composed =
          RoutineComposer.compose(
              template, pool, Set.of("LEG_ANKLE"), context(DAY.plusDays(i), Set.of()), Set.of());
      assertThat(ids(composed.orElseThrow())).doesNotContain("standing-calf-raise", "split-squat");
    }
  }

  @Test
  void validateAcceptsOnlyRuleAbidingPicksInSlotOrder() {
    Routine template = template(Difficulty.BEGINNER, squat, bridge, calf);
    var slots = template.getExercises();
    Map<String, Exercise> byId = pool.stream().collect(Collectors.toMap(Exercise::getId, e -> e));
    var valid =
        List.of(
            Map.entry(slots.get(0).getId(), "split-squat"),
            Map.entry(slots.get(2).getId(), "squat"));
    assertThat(RoutineComposer.validate(template, valid, byId, Set.of())).isPresent();

    assertThat(
            RoutineComposer.validate(
                template,
                List.of(
                    Map.entry(slots.get(0).getId(), "jump-squat"),
                    Map.entry(slots.get(1).getId(), "squat")),
                byId,
                Set.of()))
        .as("AI 자세 미판별 종목")
        .isEmpty();
    assertThat(
            RoutineComposer.validate(
                template,
                List.of(
                    Map.entry(slots.get(0).getId(), "lunge"),
                    Map.entry(slots.get(1).getId(), "squat")),
                byId,
                Set.of()))
        .as("루틴보다 어려운 종목")
        .isEmpty();
    assertThat(
            RoutineComposer.validate(
                template,
                List.of(
                    Map.entry(slots.get(1).getId(), "squat"),
                    Map.entry(slots.get(0).getId(), "glute-bridge")),
                byId,
                Set.of()))
        .as("슬롯 순서 뒤바뀜")
        .isEmpty();
    assertThat(
            RoutineComposer.validate(
                template,
                List.of(
                    Map.entry(slots.get(0).getId(), "squat"),
                    Map.entry(slots.get(1).getId(), "squat")),
                byId,
                Set.of()))
        .as("중복 종목")
        .isEmpty();
    assertThat(
            RoutineComposer.validate(
                template,
                List.of(
                    Map.entry(slots.get(0).getId(), "squat"),
                    Map.entry(slots.get(1).getId(), "dead-bug")),
                byId,
                Set.of()))
        .as("다른 분류")
        .isEmpty();
    assertThat(
            RoutineComposer.validate(
                template, List.of(Map.entry(slots.get(0).getId(), "squat")), byId, Set.of()))
        .as("종목 수 부족")
        .isEmpty();
  }

  @Test
  void materializeKeepsTemplateSetsForOriginalSlotsAndDefaultTargetsForReplacedOnes() {
    Routine template = template(Difficulty.BEGINNER, squat, bridge);
    var slots = template.getExercises();
    Map<String, Exercise> byId = pool.stream().collect(Collectors.toMap(Exercise::getId, e -> e));
    var composition =
        RoutineComposer.validate(
                template,
                List.of(
                    Map.entry(slots.get(0).getId(), "squat"),
                    Map.entry(slots.get(1).getId(), "split-squat")),
                byId,
                Set.of())
            .orElseThrow();
    Routine routine = RoutineComposer.materialize(USER, composition);

    assertThat(routine.getType()).isEqualTo(RoutineType.USER);
    assertThat(routine.isDateScoped()).isTrue();
    assertThat(routine.getOwnerUserId()).isEqualTo(USER);
    assertThat(routine.getTemplateId()).isEqualTo(template.getId());
    assertThat(routine.getDescription()).contains("스플릿 스쿼트");
    var kept = routine.getExercises().get(0);
    assertThat(kept.getSets()).hasSize(2).allMatch(s -> s.getTargetReps() == 99);
    var replaced = routine.getExercises().get(1);
    assertThat(replaced.getExercise().getId()).isEqualTo("split-squat");
    assertThat(replaced.getSets())
        .hasSize(2)
        .allMatch(s -> s.getTargetReps() == 7 && s.getRestSeconds() == 30)
        .allMatch(s -> s.getTimeLimitSeconds() == 60);

    var detail = RoutineComposer.detail(composition, routine);
    assertThat(detail.id()).isEqualTo(template.getId());
    assertThat(detail.exercises().get(1).id()).isEqualTo(slots.get(1).getId());
    assertThat(detail.exercises().get(1).exerciseId()).isEqualTo("split-squat");
  }

  @Test
  void recentHistoryCollectsExercisesAndYesterdayOrTodayCategories() throws Exception {
    var history =
        new ObjectMapper()
            .readTree(
                """
                [
                  {"completed": true, "session": {"endedAt": "2026-12-09T11:00:00Z",
                    "routineSnapshot": {"category": "LOWER_BODY",
                      "exercises": [{"exerciseId": "squat"}, {"exerciseId": "lunge"}]}}},
                  {"completed": false, "session": {"endedAt": "2026-12-08T01:00:00Z",
                    "routineSnapshot": {"category": "CORE",
                      "exercises": [{"exerciseId": "plank"}]}}},
                  {"completed": true, "session": {"endedAt": null,
                    "routineSnapshot": {"category": "CARDIO", "exercises": []}}}
                ]
                """);
    var recent = TemplateRecommendationService.recent(history, DAY);
    assertThat(recent.exerciseIds()).containsExactlyInAnyOrder("squat", "lunge", "plank");
    assertThat(recent.categories()).containsExactly(RoutineCategory.LOWER_BODY);
    assertThat(TemplateRecommendationService.recent(null, DAY).exerciseIds()).isEmpty();
  }

  private static RoutineComposer.Context context(LocalDate date, Set<String> recent) {
    return new RoutineComposer.Context(USER, date, recent);
  }

  private RoutineComposer.Composition compose(Routine template, RoutineComposer.Context ctx) {
    return RoutineComposer.compose(template, pool, Set.of(), ctx, Set.of()).orElseThrow();
  }

  private static List<String> ids(Optional<RoutineComposer.Composition> composition) {
    return ids(composition.orElseThrow());
  }

  private static List<String> ids(RoutineComposer.Composition composition) {
    return composition.choices().stream().map(c -> c.exercise().getId()).toList();
  }

  private static Exercise exercise(String id, RoutineCategory category, Difficulty difficulty) {
    Exercise e = mock(Exercise.class);
    when(e.getId()).thenReturn(id);
    when(e.getName()).thenReturn(id.equals("split-squat") ? "스플릿 스쿼트" : id);
    when(e.getCategory()).thenReturn(category);
    when(e.getMeasurementType()).thenReturn(MeasurementType.REPS);
    when(e.getEquipment()).thenReturn(Equipment.NONE);
    when(e.getAssessmentStatus()).thenReturn(AssessmentStatus.READY);
    when(e.isActive()).thenReturn(true);
    when(e.isRecommendable()).thenReturn(true);
    when(e.getDifficulty()).thenReturn(difficulty);
    when(e.getDiscomfortAreas()).thenReturn(Set.of("BACK"));
    when(e.defaultTarget(Difficulty.BEGINNER))
        .thenReturn(difficulty == Difficulty.BEGINNER ? 7 : null);
    when(e.defaultTarget(Difficulty.INTERMEDIATE)).thenReturn(11);
    when(e.defaultTarget(Difficulty.ADVANCED)).thenReturn(13);
    return e;
  }

  private static Exercise notRecommendable(String id, RoutineCategory category) {
    Exercise e = exercise(id, category, Difficulty.BEGINNER);
    when(e.isRecommendable()).thenReturn(false);
    return e;
  }

  private static Exercise planned(String id, RoutineCategory category) {
    Exercise e = exercise(id, category, Difficulty.BEGINNER);
    when(e.getAssessmentStatus()).thenReturn(AssessmentStatus.PLANNED);
    return e;
  }

  /** 슬롯마다 REPS 99회 × 2세트(휴식 30초, 제한 60초)를 가진 템플릿. */
  private static Routine template(Difficulty difficulty, Exercise... exercises) {
    UUID id = UUID.randomUUID();
    Routine t = mock(Routine.class);
    when(t.getId()).thenReturn(id);
    when(t.getType()).thenReturn(RoutineType.TEMPLATE);
    when(t.getName()).thenReturn("템플릿");
    when(t.getDescription()).thenReturn("설명");
    when(t.getDifficulty()).thenReturn(difficulty);
    when(t.getCategory()).thenReturn(RoutineCategory.LOWER_BODY);
    when(t.getInterExerciseRestSeconds()).thenReturn(45);
    List<RoutineExercise> slots = new ArrayList<>();
    for (int i = 0; i < exercises.length; i++) {
      RoutineExercise slot = mock(RoutineExercise.class);
      when(slot.getId()).thenReturn(UUID.randomUUID());
      when(slot.getExercise()).thenReturn(exercises[i]);
      when(slot.getExerciseOrder()).thenReturn(i + 1);
      List<RoutineSet> sets = new ArrayList<>();
      for (int j = 1; j <= 2; j++) {
        RoutineSet set = mock(RoutineSet.class);
        when(set.getId()).thenReturn(UUID.randomUUID());
        when(set.getSetOrder()).thenReturn(j);
        when(set.getTargetReps()).thenReturn(99);
        when(set.getWeightKg()).thenReturn(BigDecimal.ZERO);
        when(set.getRestSeconds()).thenReturn(30);
        when(set.getTimeLimitSeconds()).thenReturn(60);
        sets.add(set);
      }
      when(slot.getSets()).thenReturn(sets);
      slots.add(slot);
    }
    when(t.getExercises()).thenReturn(slots);
    return t;
  }
}
