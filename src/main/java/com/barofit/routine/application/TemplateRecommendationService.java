package com.barofit.routine.application;

import com.barofit.routine.domain.*;
import com.barofit.routine.dto.RoutineResponses.Detail;
import com.barofit.routine.repository.ExerciseRepository;
import com.barofit.routine.repository.RoutineRepository;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

@Service
public class TemplateRecommendationService {
  private static final Logger log = LoggerFactory.getLogger(TemplateRecommendationService.class);
  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

  /** 최근 수행 종목으로 보는 기간(오늘 포함 일수). */
  static final int RECENT_EXERCISE_DAYS = 3;

  private final RoutineRepository routines;
  private final ExerciseRepository exercises;
  private final WorkoutPlanService plans;
  private final Clock clock;
  private final RestClient identity;

  @org.springframework.beans.factory.annotation.Value(
      "${barofit.workout.base-url:http://localhost:3006}")
  private String workoutBaseUrl;

  public TemplateRecommendationService(
      RoutineRepository routines,
      ExerciseRepository exercises,
      WorkoutPlanService plans,
      Clock clock,
      @Value("${barofit.identity.base-url:http://localhost:3004}") String identityBaseUrl) {
    this.routines = routines;
    this.exercises = exercises;
    this.plans = plans;
    this.clock = clock;
    var requestFactory =
        new JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
    requestFactory.setReadTimeout(Duration.ofSeconds(3));
    this.identity =
        RestClient.builder().baseUrl(identityBaseUrl).requestFactory(requestFactory).build();
  }

  public record Recommendation(
      Detail template, String reason, boolean assessmentReady, Integer estimatedKcal) {}

  public record Result(List<Recommendation> recommendations, String notice) {}

  @Transactional(readOnly = true)
  public Result recommend(UUID userId, String accessToken) {
    JsonNode me = me(userId, accessToken);
    Profile profile = Profile.from(me.path("profile"));
    BigDecimal weightKg = weight(me);
    List<Routine> candidates = routines.findByTypeOrderByCreatedAtAscIdAsc(RoutineType.TEMPLATE);
    try {
      JsonNode state =
          workout()
              .get()
              .uri("/api/v1/workout-sessions/engagement")
              .headers(h -> h.setBearerAuth(accessToken))
              .retrieve()
              .body(JsonNode.class);
      if (state == null || !state.path("weeks").isArray())
        throw new RoutineException(RoutineErrorCode.WORKOUT_UNAVAILABLE);
      boolean first = true;
      for (JsonNode week : state.path("weeks"))
        if (week.path("actualDays").asInt() > 0) first = false;
      if (first) return firstWorkout(profile, candidates, weightKg);
    } catch (RestClientException e) {
      throw new RoutineException(RoutineErrorCode.WORKOUT_UNAVAILABLE);
    }
    LocalDate today = LocalDate.now(clock.withZone(SEOUL));
    Recent recent = recent(today, accessToken);
    return select(
        profile,
        candidates,
        weightKg,
        exercises.findByActiveTrueOrderByDisplayOrderAsc(),
        new RoutineComposer.Context(userId, today, recent.exerciseIds()),
        recent.categories());
  }

  /** 추천 카드에서 고른 조합(템플릿 슬롯 ID → 종목 ID)을 검증해 날짜별 루틴으로 저장하고 그날 계획에 배정한다. */
  @Transactional
  public WorkoutPlanService.Day choose(
      UUID userId,
      LocalDate date,
      UUID templateId,
      List<Map.Entry<UUID, String>> picks,
      String accessToken) {
    Profile profile = Profile.from(me(userId, accessToken).path("profile"));
    Difficulty target = target(profile);
    Routine template =
        routines
            .findByIdAndType(templateId, RoutineType.TEMPLATE)
            .filter(CatalogVisibility::available)
            .orElseThrow(() -> new RoutineException(RoutineErrorCode.TEMPLATE_NOT_FOUND));
    // 첫 운동 추천은 경력과 상관없이 초급 템플릿이므로 난이도 상한만 확인한다.
    if (template.getDifficulty().ordinal() > target.ordinal()
        || !DiscomfortRecommendationPolicy.eligible(template, profile.discomfortAreas))
      throw new RoutineException(RoutineErrorCode.INVALID_PLAN);
    Map<String, Exercise> byId = new HashMap<>();
    exercises
        .findAllById(picks.stream().map(Map.Entry::getValue).distinct().toList())
        .forEach(e -> byId.put(e.getId(), e));
    var composition =
        RoutineComposer.validate(template, picks, byId, profile.discomfortAreas)
            .orElseThrow(() -> new RoutineException(RoutineErrorCode.INVALID_PLAN));
    return plans.assignComposed(
        userId, date, RoutineComposer.materialize(userId, composition), accessToken);
  }

  private JsonNode me(UUID userId, String accessToken) {
    JsonNode me;
    try {
      me =
          identity
              .get()
              .uri("/api/v1/users/me")
              .headers(h -> h.setBearerAuth(accessToken))
              .retrieve()
              .body(JsonNode.class);
    } catch (RestClientException e) {
      throw new RoutineException(RoutineErrorCode.PROFILE_UNAVAILABLE);
    }
    if (me == null || !userId.toString().equals(me.path("id").asText())) {
      throw new RoutineException(RoutineErrorCode.PROFILE_UNAVAILABLE);
    }
    if (!me.path("isOnboarded").asBoolean()
        || me.path("profile").isMissingNode()
        || me.path("profile").isNull()) {
      throw new RoutineException(RoutineErrorCode.ONBOARDING_REQUIRED);
    }
    return me;
  }

  private static BigDecimal weight(JsonNode me) {
    return me.path("profile").path("weightKg").isNumber()
        ? me.path("profile").path("weightKg").decimalValue()
        : null;
  }

  private RestClient workout() {
    var factory =
        new JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
    factory.setReadTimeout(Duration.ofSeconds(3));
    return RestClient.builder().baseUrl(workoutBaseUrl).requestFactory(factory).build();
  }

  record Recent(Set<String> exerciseIds, Set<RoutineCategory> categories) {
    static Recent none() {
      return new Recent(Set.of(), Set.of());
    }
  }

  /**
   * 최근 {@value #RECENT_EXERCISE_DAYS}일의 종료 세션에서 수행 종목과, 어제·오늘 수행한 루틴 분류를 모은다. 다양화는 부가 기능이므로 workout
   * 조회에 실패해도 추천은 기록 없이 계속한다.
   */
  Recent recent(LocalDate today, String accessToken) {
    try {
      JsonNode history =
          workout()
              .get()
              .uri(
                  "/api/v1/workout-sessions/history?startDate={start}&endDate={end}",
                  today.minusDays(RECENT_EXERCISE_DAYS - 1),
                  today)
              .headers(h -> h.setBearerAuth(accessToken))
              .retrieve()
              .body(JsonNode.class);
      return recent(history, today);
    } catch (RestClientException | IllegalArgumentException e) {
      log.warn("최근 운동 기록 조회 실패, 기록 없이 추천합니다: {}", e.getMessage());
      return Recent.none();
    }
  }

  static Recent recent(JsonNode history, LocalDate today) {
    if (history == null || !history.isArray()) return Recent.none();
    Set<String> ids = new HashSet<>();
    Set<RoutineCategory> categories = EnumSet.noneOf(RoutineCategory.class);
    for (JsonNode item : history) {
      JsonNode session = item.path("session");
      JsonNode snapshot = session.path("routineSnapshot");
      for (JsonNode exercise : snapshot.path("exercises")) {
        String id = exercise.path("exerciseId").asText("");
        if (!id.isBlank()) ids.add(id);
      }
      String ended = session.path("endedAt").asText("");
      String category = snapshot.path("category").asText("");
      if (ended.isBlank() || category.isBlank()) continue;
      LocalDate day = Instant.parse(ended).atZone(SEOUL).toLocalDate();
      if (!day.isBefore(today.minusDays(1))) {
        try {
          categories.add(RoutineCategory.valueOf(category));
        } catch (IllegalArgumentException ignored) {
          // 알 수 없는 분류는 무시한다.
        }
      }
    }
    return new Recent(Set.copyOf(ids), Set.copyOf(categories));
  }

  static Result firstWorkout(Profile profile, List<Routine> templates, BigDecimal weightKg) {
    var lowerId = UUID.fromString("00000000-0000-0000-0000-000000000004");
    var easy =
        templates.stream()
            .filter(CatalogVisibility::available)
            .filter(t -> t.getDifficulty() == Difficulty.BEGINNER)
            .filter(t -> DiscomfortRecommendationPolicy.eligible(t, profile.discomfortAreas))
            .sorted(
                Comparator.<Routine>comparingInt(t ->
                        t.getId().equals(lowerId)
                            ? 0
                            : t.getCategory() == RoutineCategory.LOWER_BODY ? 1 : 2)
                    .thenComparingInt(t -> WorkoutEstimate.of(t, weightKg).estimatedMinutes())
                    .thenComparing(Routine::getId))
            .findFirst();
    if (easy.isEmpty()) return new Result(List.of(), "불편 부위 조건에 맞는 쉬운 첫 운동이 없어요.");
    var routine = easy.get();
    return new Result(
        List.of(
            new Recommendation(
                Detail.from(routine),
                "첫 운동은 가벼운 초급 루틴으로 시작해요.",
                true,
                WorkoutEstimate.of(routine, weightKg).estimatedKcal())),
        "각 종목의 시작 자세와 촬영 방향을 먼저 확인해 주세요.");
  }

  static Result select(Profile profile, List<Routine> templates) {
    return select(profile, templates, null);
  }

  /** 추천 루틴마다 예상 칼로리(estimatedKcal)도 함께 계산한다. weightKg가 없으면 null. */
  static Result select(Profile profile, List<Routine> templates, BigDecimal weightKg) {
    Map<String, Exercise> pool = new LinkedHashMap<>();
    templates.forEach(t ->
        t.getExercises().forEach(e -> pool.putIfAbsent(e.getExercise().getId(), e.getExercise())));
    return select(
        profile, templates, weightKg, pool.values(), RoutineComposer.Context.none(), Set.of());
  }

  static Difficulty target(Profile profile) {
    return switch (profile.experienceLevel) {
      case "NOVICE", "BEGINNER" -> Difficulty.BEGINNER;
      case "INTERMEDIATE" -> Difficulty.INTERMEDIATE;
      case "ADVANCED" ->
          profile.weeklyWorkoutDays <= 2 ? Difficulty.INTERMEDIATE : Difficulty.ADVANCED;
      default -> throw new RoutineException(RoutineErrorCode.PROFILE_UNAVAILABLE);
    };
  }

  /**
   * 템플릿을 틀로 골라 종목 조합을 만든다. 틀은 난이도 → 최근(어제·오늘) 수행 분류 후순위 → 목표 분류 우선순위 → 사용자·날짜 seed 순으로 고르고, 분류가 겹치지
   * 않게 3개를 채운다. 앞선 카드에서 쓴 종목은 다음 카드에서 뒤로 민다.
   */
  static Result select(
      Profile profile,
      List<Routine> templates,
      BigDecimal weightKg,
      Collection<Exercise> pool,
      RoutineComposer.Context context,
      Set<RoutineCategory> recentCategories) {
    Difficulty target = target(profile);
    List<RoutineCategory> priority =
        switch (profile.goal) {
          case "WEIGHT_LOSS", "ENDURANCE" ->
              List.of(
                  RoutineCategory.CARDIO,
                  RoutineCategory.FULL_BODY,
                  RoutineCategory.LOWER_BODY,
                  RoutineCategory.CORE,
                  RoutineCategory.UPPER_BODY,
                  RoutineCategory.BACK);
          case "STRENGTH", "HABIT" ->
              List.of(
                  RoutineCategory.FULL_BODY,
                  RoutineCategory.LOWER_BODY,
                  RoutineCategory.UPPER_BODY,
                  RoutineCategory.BACK,
                  RoutineCategory.CORE,
                  RoutineCategory.CARDIO);
          case "POSTURE" ->
              List.of(
                  RoutineCategory.CORE,
                  RoutineCategory.BACK,
                  RoutineCategory.FULL_BODY,
                  RoutineCategory.LOWER_BODY,
                  RoutineCategory.UPPER_BODY,
                  RoutineCategory.CARDIO);
          default -> throw new RoutineException(RoutineErrorCode.PROFILE_UNAVAILABLE);
        };
    List<Routine> eligible =
        templates.stream()
            .filter(t -> t.getCategory() != null)
            .filter(CatalogVisibility::available)
            .filter(t -> t.getDifficulty().ordinal() <= target.ordinal())
            .filter(t -> DiscomfortRecommendationPolicy.eligible(t, profile.discomfortAreas))
            .sorted(
                Comparator.<Routine>comparingInt(
                        t -> target.ordinal() - t.getDifficulty().ordinal())
                    .thenComparingInt(t -> recentCategories.contains(t.getCategory()) ? 1 : 0)
                    .thenComparingInt(t -> priority.indexOf(t.getCategory()))
                    .thenComparingLong(t -> RoutineComposer.seed(context, t.getId()))
                    .thenComparing(Routine::getId))
            .toList();
    List<RoutineComposer.Composition> selected = new ArrayList<>();
    Set<String> used = new HashSet<>();
    Set<RoutineCategory> seen = EnumSet.noneOf(RoutineCategory.class);
    for (boolean distinct : new boolean[] {true, false}) {
      for (Routine candidate : eligible) {
        if (selected.size() == 3) break;
        if (selected.stream().anyMatch(c -> c.template() == candidate)) continue;
        if (distinct && seen.contains(candidate.getCategory())) continue;
        var composed =
            RoutineComposer.compose(candidate, pool, profile.discomfortAreas, context, used);
        if (composed.isEmpty()) continue;
        selected.add(composed.get());
        seen.add(candidate.getCategory());
        composed.get().choices().forEach(c -> used.add(c.exercise().getId()));
      }
    }
    List<Recommendation> results =
        selected.stream()
            .map(c -> {
              Routine routine = RoutineComposer.materialize(context.userId(), c);
              return new Recommendation(
                  RoutineComposer.detail(c, routine),
                  reason(c.template(), target, priority.getFirst()),
                  c.choices().stream()
                      .allMatch(e -> e.exercise().getAssessmentStatus() == AssessmentStatus.READY),
                  WorkoutEstimate.of(routine, weightKg).estimatedKcal());
            })
            .toList();
    String notice =
        results.size() < 2
            ? "불편 부위와 현재 운동 경력에 맞는 후보가 2개 미만입니다. 조건을 무시해 추천 수를 채우지 않습니다."
            : "추천은 목표·경력·빈도·불편 부위와 최근 운동 기록을 반영해 매일 종목 조합을 바꿉니다. 자세 판정 준비 상태와 필요한 기구를 확인하고, 운동 중 통증이 심해지면 중단해 주세요.";
    return new Result(results, notice);
  }

  private static String reason(Routine routine, Difficulty target, RoutineCategory preferred) {
    String category = routine.getCategory() == preferred ? "운동 목표에 맞는 분류" : "운동 목표를 보완하는 분류";
    String level = routine.getDifficulty() == target ? "운동 경력에 맞는 난이도" : "운동 경력보다 낮은 난이도";
    return category + "와 " + level + "를 기준으로 선택했습니다.";
  }

  record Profile(
      String goal, String experienceLevel, int weeklyWorkoutDays, Set<String> discomfortAreas) {
    static Profile from(JsonNode node) {
      JsonNode areas = node.path("discomfortAreas");
      if (!areas.isArray()
          || !node.hasNonNull("goal")
          || !node.hasNonNull("experienceLevel")
          || !node.hasNonNull("weeklyWorkoutDays")) {
        throw new RoutineException(RoutineErrorCode.PROFILE_UNAVAILABLE);
      }
      Set<String> values = new HashSet<>();
      areas.forEach(area -> values.add(area.asText()));
      return new Profile(
          node.path("goal").asText(),
          node.path("experienceLevel").asText(),
          node.path("weeklyWorkoutDays").asInt(),
          values);
    }
  }
}
