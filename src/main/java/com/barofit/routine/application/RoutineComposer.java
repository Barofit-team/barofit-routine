package com.barofit.routine.application;

import com.barofit.routine.domain.*;
import com.barofit.routine.dto.RoutineResponses.Detail;
import com.barofit.routine.dto.RoutineResponses.ExerciseItem;
import com.barofit.routine.dto.RoutineResponses.SetItem;
import java.time.LocalDate;
import java.util.*;

/**
 * 템플릿을 틀(슬롯)로 쓰고 슬롯마다 종목을 다시 채워 추천 루틴의 종목 조합을 만든다.
 *
 * <p>슬롯 규칙: 같은 분류·측정 방식, AI 자세 판별 가능(recommendable·READY), 종목 난이도 ≤ 루틴 난이도, 루틴 안에서 중복 없음. 불편 부위는 원래
 * 종목이 해당 부위에 걸리지 않는 슬롯에 걸리는 종목을 넣지 않는다(템플릿보다 영향 종목이 늘지 않는다). 후보가 없는 슬롯은 뺀다. 후보 순서는 최근 수행 종목 → 앞선 추천
 * 카드에서 쓴 종목 순으로 뒤로 밀고, 나머지는 사용자·날짜 seed로 섞는다. 같은 날에는 같은 조합이 나오고 날짜가 바뀌면 순환한다.
 */
final class RoutineComposer {
  static final int MIN_EXERCISES = 2;

  private RoutineComposer() {}

  /** 조합에 쓰는 사용자·날짜 정보. recentExerciseIds는 최근 수행한 종목 ID다. */
  record Context(UUID userId, LocalDate date, Set<String> recentExerciseIds) {
    Context {
      recentExerciseIds = Set.copyOf(recentExerciseIds);
    }

    static Context none() {
      return new Context(new UUID(0, 0), LocalDate.EPOCH, Set.of());
    }
  }

  record Choice(RoutineExercise slot, Exercise exercise) {
    boolean original() {
      return slot.getExercise().getId().equals(exercise.getId());
    }
  }

  record Composition(Routine template, List<Choice> choices) {
    Composition {
      choices = List.copyOf(choices);
    }

    boolean changed() {
      return choices.size() != template.getExercises().size()
          || !choices.stream().allMatch(Choice::original);
    }
  }

  static Optional<Composition> compose(
      Routine template,
      Collection<Exercise> pool,
      Set<String> discomfortAreas,
      Context context,
      Set<String> avoid) {
    Set<String> areas = areas(discomfortAreas);
    long seed = seed(context, template.getId());
    Set<String> used = new HashSet<>();
    List<Choice> choices = new ArrayList<>();
    for (RoutineExercise slot : template.getExercises()) {
      long slotSeed = mix(seed ^ slot.getExerciseOrder());
      pool.stream()
          .filter(candidate -> !used.contains(candidate.getId()))
          .filter(candidate -> fits(template, slot, candidate, areas))
          .min(
              Comparator.<Exercise>comparingInt(
                      e -> context.recentExerciseIds().contains(e.getId()) ? 1 : 0)
                  .thenComparingInt(e -> avoid.contains(e.getId()) ? 1 : 0)
                  .thenComparingLong(e -> mix(slotSeed ^ e.getId().hashCode()))
                  .thenComparing(Exercise::getId))
          .ifPresent(chosen -> {
            used.add(chosen.getId());
            choices.add(new Choice(slot, chosen));
          });
    }
    if (!acceptable(template, choices, areas)) return Optional.empty();
    return Optional.of(new Composition(template, choices));
  }

  /**
   * 클라이언트가 고른 조합을 다시 검증한다. 슬롯은 템플릿 순서대로 중복 없이, 종목은 슬롯 규칙을 지켜야 한다. 템플릿 자체의 추천 가능 여부(난이도 상한·공개·불편 부위
   * 비율)는 호출하는 쪽에서 확인한다.
   */
  static Optional<Composition> validate(
      Routine template,
      List<Map.Entry<UUID, String>> picks,
      Map<String, Exercise> exercises,
      Set<String> discomfortAreas) {
    Set<String> areas = areas(discomfortAreas);
    List<RoutineExercise> slots = template.getExercises();
    Set<String> used = new HashSet<>();
    List<Choice> choices = new ArrayList<>();
    int cursor = 0;
    for (var pick : picks) {
      while (cursor < slots.size() && !slots.get(cursor).getId().equals(pick.getKey())) cursor++;
      if (cursor == slots.size()) return Optional.empty();
      RoutineExercise slot = slots.get(cursor++);
      Exercise exercise = exercises.get(pick.getValue());
      if (exercise == null || !used.add(exercise.getId()) || !fits(template, slot, exercise, areas))
        return Optional.empty();
      choices.add(new Choice(slot, exercise));
    }
    if (!acceptable(template, choices, areas)) return Optional.empty();
    return Optional.of(new Composition(template, choices));
  }

  /** 저장 전 날짜별 사용자 루틴으로 만든다. 원래 종목 슬롯은 템플릿 세트를, 바뀐 슬롯은 종목 기본 목표를 쓴다. */
  static Routine materialize(UUID owner, Composition composition) {
    Routine template = composition.template();
    Routine copy = Routine.copyForDate(owner, template, template.getInterExerciseRestSeconds());
    if (composition.changed())
      copy.manage(
          template.getName(),
          description(composition),
          template.getDifficulty(),
          template.getCategory());
    int order = 1;
    for (Choice choice : composition.choices()) {
      RoutineExercise item = new RoutineExercise(copy, choice.exercise(), order++);
      Integer target =
          choice.original() ? null : choice.exercise().defaultTarget(template.getDifficulty());
      boolean reps = choice.exercise().getMeasurementType() == MeasurementType.REPS;
      for (RoutineSet source : choice.slot().getSets()) {
        RoutineSet set =
            new RoutineSet(
                item,
                source.getSetOrder(),
                target == null ? source.getTargetReps() : reps ? target : null,
                target == null ? source.getTargetDurationSeconds() : reps ? null : target,
                source.getWeightKg(),
                source.getRestSeconds());
        set.changeTimeLimit(source.getTimeLimitSeconds());
        item.addSet(set);
      }
      copy.addExercise(item);
    }
    return copy;
  }

  /**
   * 추천 응답용 상세. 아직 저장 전이라 루틴 ID는 템플릿 ID, 종목·세트 ID는 템플릿 슬롯 ID를 그대로 쓴다. 클라이언트는 이 슬롯 ID와 종목 ID로 조합을 배정
   * 요청한다.
   */
  static Detail detail(Composition composition, Routine materialized) {
    Routine template = composition.template();
    List<ExerciseItem> items = new ArrayList<>();
    for (int i = 0; i < composition.choices().size(); i++) {
      RoutineExercise slot = composition.choices().get(i).slot();
      ExerciseItem built = ExerciseItem.from(materialized.getExercises().get(i));
      List<SetItem> sets = new ArrayList<>();
      for (int j = 0; j < built.sets().size(); j++) {
        SetItem s = built.sets().get(j);
        sets.add(
            new SetItem(
                slot.getSets().get(j).getId(),
                s.order(),
                s.targetReps(),
                s.targetDurationSeconds(),
                s.weightKg(),
                s.restSeconds(),
                s.timeLimitSeconds()));
      }
      items.add(
          new ExerciseItem(
              slot.getId(),
              built.exerciseId(),
              built.name(),
              built.measurementType(),
              built.order(),
              built.category(),
              built.equipment(),
              built.assessmentStatus(),
              built.preparation(),
              built.instructions(),
              built.precautions(),
              built.introTtsText(),
              List.copyOf(sets)));
    }
    return new Detail(
        template.getId(),
        materialized.getName(),
        materialized.getDescription(),
        template.getDifficulty(),
        RoutineType.TEMPLATE,
        template.getId(),
        template.getCategory(),
        List.copyOf(items),
        template.getCreatedAt(),
        template.getUpdatedAt(),
        template.getInterExerciseRestSeconds());
  }

  static boolean fits(
      Routine template, RoutineExercise slot, Exercise candidate, Set<String> areas) {
    Exercise original = slot.getExercise();
    if (!candidate.isRecommendable()
        || !CatalogVisibility.available(candidate)
        || slot.getSets().isEmpty()
        || candidate.getCategory() != original.getCategory()
        || candidate.getMeasurementType() != original.getMeasurementType()
        || candidate.getDifficulty() == null
        || candidate.getDifficulty().ordinal() > template.getDifficulty().ordinal()) return false;
    boolean same = candidate.getId().equals(original.getId());
    if (!same && candidate.defaultTarget(template.getDifficulty()) == null) return false;
    if (areas.isEmpty() || same) return true;
    // 매핑 없는 종목은 확인 전까지 불편 부위가 있는 사용자에게 넣지 않는다(DiscomfortRecommendationPolicy와 같다).
    if (candidate.getDiscomfortAreas().isEmpty()) return false;
    return !affected(candidate, areas) || affected(original, areas);
  }

  private static boolean acceptable(Routine template, List<Choice> choices, Set<String> areas) {
    // 종목이 1개뿐인 템플릿(첫 운동용 초급 하체)은 그대로 허용한다.
    if (choices.isEmpty()
        || choices.size() < Math.min(MIN_EXERCISES, template.getExercises().size())) return false;
    if (areas.isEmpty()) return true;
    long count = choices.stream().filter(c -> affected(c.exercise(), areas)).count();
    return count * 2 < choices.size();
  }

  private static boolean affected(Exercise exercise, Set<String> areas) {
    return exercise.getDiscomfortAreas().stream().anyMatch(areas::contains);
  }

  private static Set<String> areas(Set<String> selected) {
    Set<String> areas = new HashSet<>(selected);
    areas.remove("NONE");
    return areas;
  }

  private static String description(Composition composition) {
    StringJoiner names = new StringJoiner(", ");
    composition.choices().forEach(c -> names.add(c.exercise().getName()));
    return names + "으로 구성한 오늘의 조합입니다.";
  }

  static long seed(Context context, UUID templateId) {
    long h =
        context.userId().getMostSignificantBits() * 31 + context.userId().getLeastSignificantBits();
    h = mix(h ^ context.date().toEpochDay() * 0x9E3779B97F4A7C15L);
    return mix(h ^ templateId.getMostSignificantBits() ^ templateId.getLeastSignificantBits());
  }

  /** SplitMix64 finalizer. JVM·실행마다 같은 값을 낸다. */
  static long mix(long z) {
    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    return z ^ (z >>> 31);
  }
}
