package com.barofit.routine.application;

import com.barofit.routine.domain.*;
import com.barofit.routine.dto.DailyRoutineCustomization;
import com.barofit.routine.dto.RoutineResponses.Detail;
import com.barofit.routine.dto.RoutineResponses.ExerciseItem;
import com.barofit.routine.repository.*;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

@Service
public class WorkoutPlanService {
  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
  private final WorkoutPlanRepository plans;
  private final RoutineRepository routines;
  private final RestClient identity;
  private final Clock clock;

  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.jdbc.core.JdbcTemplate engagementJdbc;

  @org.springframework.beans.factory.annotation.Value(
      "${barofit.workout.base-url:http://localhost:3006}")
  private String workoutBaseUrl;

  public WorkoutPlanService(
      WorkoutPlanRepository plans,
      RoutineRepository routines,
      Clock clock,
      @Value("${barofit.identity.base-url:http://localhost:3004}") String identityBaseUrl) {
    this.plans = plans;
    this.routines = routines;
    this.clock = clock;
    var factory =
        new JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
    factory.setReadTimeout(Duration.ofSeconds(3));
    this.identity = RestClient.builder().baseUrl(identityBaseUrl).requestFactory(factory).build();
  }

  public enum StepType {
    EXERCISE,
    REST
  }

  public record Step(StepType type, ExerciseItem exercise, Integer restSeconds) {}

  public record Day(
      LocalDate date,
      UUID planId,
      Detail routine,
      List<Step> steps,
      Integer estimatedMinutes,
      Integer estimatedKcal,
      Long version) {}

  public record Week(LocalDate weekStart, List<Day> days) {}

  public record MonthlyPlan(LocalDate date, UUID planId, UUID routineId, String routineName) {}

  @Transactional(readOnly = true)
  public List<MonthlyPlan> month(UUID userId, int year, int month) {
    YearMonth period;
    try {
      period = YearMonth.of(year, month);
    } catch (DateTimeException ex) {
      throw new RoutineException(RoutineErrorCode.INVALID_PLAN);
    }
    return plans
        .findByOwnerUserIdAndPlanDateBetweenOrderByPlanDateAsc(
            userId, period.atDay(1), period.atEndOfMonth())
        .stream()
        .filter(plan -> CatalogVisibility.available(plan.getRoutine()))
        .map(plan ->
            new MonthlyPlan(
                plan.getPlanDate(),
                plan.getId(),
                plan.getRoutine().getId(),
                plan.getRoutine().getName()))
        .toList();
  }

  @Transactional
  public Day assign(UUID userId, LocalDate date, UUID routineId, String accessToken) {
    lockPlans(userId);
    Routine routine =
        routines
            .findById(routineId)
            .filter(r -> r.getType() == RoutineType.TEMPLATE || userId.equals(r.getOwnerUserId()))
            .orElseThrow(() -> new RoutineException(RoutineErrorCode.ROUTINE_NOT_FOUND));
    if (routine.getExercises().isEmpty()
        || routine.getExercises().stream()
            .anyMatch(
                e -> !CatalogVisibility.available(e.getExercise()) || e.getSets().isEmpty())) {
      throw new RoutineException(RoutineErrorCode.INVALID_PLAN);
    }
    Instant now = clock.instant();
    WorkoutPlan plan =
        plans
            .findByOwnerUserIdAndPlanDate(userId, date)
            .orElseGet(() -> new WorkoutPlan(userId, date, routine, now));
    plan.assign(routine, now);
    try {
      plans.saveAndFlush(plan);
    } catch (DataIntegrityViolationException e) {
      throw new RoutineException(RoutineErrorCode.PLAN_CONFLICT);
    }
    return day(date, plan, weight(userId, accessToken));
  }

  @Transactional
  public Day customize(UUID userId, LocalDate date, DailyRoutineCustomization input, String token) {
    lockPlans(userId);
    Routine source =
        routines
            .findById(input.sourceRoutineId())
            .filter(r -> r.getType() == RoutineType.TEMPLATE || userId.equals(r.getOwnerUserId()))
            .orElseThrow(() -> new RoutineException(RoutineErrorCode.ROUTINE_NOT_FOUND));
    if (java.time.Duration.between(source.getUpdatedAt(), input.sourceUpdatedAt())
            .abs()
            .compareTo(java.time.Duration.ofMillis(1))
        > 0) throw new RoutineException(RoutineErrorCode.PLAN_CONFLICT);
    var existing = plans.findByOwnerUserIdAndPlanDate(userId, date);
    UUID current = existing.map(p -> p.getRoutine().getId()).orElse(null);
    if (!Objects.equals(current, input.expectedRoutineId()))
      throw new RoutineException(RoutineErrorCode.PLAN_CONFLICT);
    Map<UUID, RoutineExercise> allowed = new HashMap<>();
    for (var e : source.getExercises()) allowed.put(e.getId(), e);
    Set<UUID> used = new HashSet<>();
    for (var edit : input.exercises()) {
      var e = allowed.get(edit.sourceRoutineExerciseId());
      if (e == null
          || !used.add(edit.sourceRoutineExerciseId())
          || !CatalogVisibility.available(e.getExercise()))
        throw new RoutineException(RoutineErrorCode.INVALID_PLAN);
      for (var set : edit.sets()) {
        boolean reps = e.getExercise().getMeasurementType() == MeasurementType.REPS;
        if (reps
            ? set.targetReps() == null
                || set.targetDurationSeconds() != null
                || set.timeLimitSeconds() == null
            : set.targetDurationSeconds() == null
                || set.targetReps() != null
                || set.timeLimitSeconds() != null)
          throw new RoutineException(RoutineErrorCode.INVALID_PLAN);
      }
    }
    Routine copy = Routine.copyForDate(userId, source, input.interExerciseRestSeconds());
    int order = 1;
    for (var edit : input.exercises()) {
      var e =
          new RoutineExercise(
              copy, allowed.get(edit.sourceRoutineExerciseId()).getExercise(), order++);
      int setOrder = 1;
      for (var target : edit.sets()) {
        var set =
            new RoutineSet(
                e,
                setOrder++,
                target.targetReps(),
                target.targetDurationSeconds(),
                target.weightKg(),
                target.restSeconds());
        set.changeTimeLimit(target.timeLimitSeconds());
        e.addSet(set);
      }
      copy.addExercise(e);
    }
    routines.saveAndFlush(copy);
    return assign(userId, date, copy.getId(), token);
  }

  /** 추천 조합으로 만든 날짜별 사용자 루틴을 저장하고 그날 계획에 배정한다. 검증은 호출하는 쪽에서 끝낸다. */
  @Transactional
  public Day assignComposed(UUID userId, LocalDate date, Routine composed, String token) {
    if (composed.getType() != RoutineType.USER
        || !composed.isDateScoped()
        || !userId.equals(composed.getOwnerUserId()))
      throw new RoutineException(RoutineErrorCode.INVALID_PLAN);
    lockPlans(userId);
    routines.saveAndFlush(composed);
    return assign(userId, date, composed.getId(), token);
  }

  @Transactional
  public void remove(UUID userId, LocalDate date) {
    lockPlans(userId);
    plans.findByOwnerUserIdAndPlanDate(userId, date).ifPresent(plans::delete);
  }

  @Transactional(readOnly = true)
  public Week week(UUID userId, LocalDate weekStart, String accessToken) {
    if (weekStart.getDayOfWeek() != DayOfWeek.MONDAY) {
      throw new RoutineException(RoutineErrorCode.INVALID_PLAN);
    }
    Map<LocalDate, WorkoutPlan> byDate = new HashMap<>();
    plans
        .findByOwnerUserIdAndPlanDateBetweenOrderByPlanDateAsc(
            userId, weekStart, weekStart.plusDays(6))
        .forEach(plan -> byDate.put(plan.getPlanDate(), plan));
    BigDecimal weight = weight(userId, accessToken);
    List<Day> days = new ArrayList<>(7);
    for (int i = 0; i < 7; i++) {
      LocalDate date = weekStart.plusDays(i);
      days.add(day(date, byDate.get(date), weight));
    }
    return new Week(weekStart, List.copyOf(days));
  }

  @Transactional(readOnly = true)
  public Day today(UUID userId, String accessToken) {
    LocalDate date = LocalDate.now(clock.withZone(SEOUL));
    return day(
        date,
        plans.findByOwnerUserIdAndPlanDate(userId, date).orElse(null),
        weight(userId, accessToken));
  }

  @Transactional(readOnly = true)
  public Day date(UUID userId, LocalDate date, String accessToken) {
    return day(
        date,
        plans.findByOwnerUserIdAndPlanDate(userId, date).orElse(null),
        weight(userId, accessToken));
  }

  private Day day(LocalDate date, WorkoutPlan plan, BigDecimal weightKg) {
    if (plan == null || !CatalogVisibility.available(plan.getRoutine()))
      return new Day(date, null, null, List.of(), null, null, null);
    Routine routine = plan.getRoutine();
    List<Step> steps = new ArrayList<>();
    Detail detail = Detail.from(routine);
    List<ExerciseItem> items = detail.exercises();
    for (int i = 0; i < items.size(); i++) {
      ExerciseItem item = items.get(i);
      steps.add(new Step(StepType.EXERCISE, item, null));
      if (i + 1 < items.size()) {
        steps.add(new Step(StepType.REST, null, routine.getInterExerciseRestSeconds()));
      }
    }
    WorkoutEstimate.Result estimate = WorkoutEstimate.of(routine, weightKg);
    return new Day(
        date,
        plan.getId(),
        detail,
        List.copyOf(steps),
        estimate.estimatedMinutes(),
        estimate.estimatedKcal(),
        plan.getVersion());
  }

  private void lockPlans(UUID user) {
    engagementJdbc.queryForObject(
        "SELECT pg_advisory_xact_lock(hashtextextended(?,1))", Object.class, user.toString());
  }

  public record Move(
      LocalDate beforeDate,
      LocalDate afterDate,
      UUID routineId,
      String routineName,
      UUID planId,
      long version) {}

  public record PostponeResult(java.util.List<Move> changes) {}

  @Transactional
  public PostponeResult postpone(
      UUID user,
      LocalDate date,
      UUID expectedPlanId,
      long expectedVersion,
      java.util.List<Move> expectedChanges,
      String accessToken) {
    lockPlans(user);
    LocalDate today = LocalDate.now(clock.withZone(SEOUL));
    LocalDate end = today.with(java.time.temporal.TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
    if (date.isBefore(today) || date.isAfter(end))
      throw new RoutineException(RoutineErrorCode.INVALID_PLAN);
    var origin =
        plans
            .findByOwnerUserIdAndPlanDate(user, date)
            .orElseThrow(() -> new RoutineException(RoutineErrorCode.INVALID_PLAN));
    if (!origin.getId().equals(expectedPlanId) || origin.getVersion() != expectedVersion)
      throw new RoutineException(RoutineErrorCode.PLAN_CONFLICT);
    LocalDate empty = date.plusDays(1);
    while (!empty.isAfter(end) && plans.findByOwnerUserIdAndPlanDate(user, empty).isPresent())
      empty = empty.plusDays(1);
    if (empty.isAfter(end)) throw new RoutineException(RoutineErrorCode.INVALID_PLAN);
    // Fail closed when Workout cannot verify completed dates. Never move a completed day's plan.
    java.util.Set<LocalDate> completed = new java.util.HashSet<>();
    try {
      var factory =
          new JdkClientHttpRequestFactory(
              java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
      factory.setReadTimeout(Duration.ofSeconds(3));
      JsonNode state =
          RestClient.builder()
              .baseUrl(workoutBaseUrl)
              .requestFactory(factory)
              .build()
              .get()
              .uri(
                  "/api/v1/workout-sessions/weekly-progress?weekStart="
                      + today.with(
                          java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)))
              .headers(h -> h.setBearerAuth(accessToken))
              .retrieve()
              .body(JsonNode.class);
      if (state == null || !state.path("completedDates").isArray())
        throw new RoutineException(RoutineErrorCode.WORKOUT_UNAVAILABLE);
      state.path("completedDates").forEach(d -> completed.add(LocalDate.parse(d.asText())));
    } catch (RestClientException e) {
      throw new RoutineException(RoutineErrorCode.WORKOUT_UNAVAILABLE);
    }
    var changes = new java.util.ArrayList<Move>();
    for (LocalDate cursor = date; cursor.isBefore(empty); cursor = cursor.plusDays(1)) {
      if (completed.contains(cursor) || completed.contains(cursor.plusDays(1)))
        throw new RoutineException(RoutineErrorCode.PLAN_CONFLICT);
      var plan = plans.findByOwnerUserIdAndPlanDate(user, cursor).orElseThrow();
      changes.add(
          new Move(
              cursor,
              cursor.plusDays(1),
              plan.getRoutine().getId(),
              plan.getRoutine().getName(),
              plan.getId(),
              plan.getVersion()));
    }
    if (!changes.equals(expectedChanges))
      throw new RoutineException(RoutineErrorCode.PLAN_CONFLICT);
    for (int i = changes.size() - 1; i >= 0; i--) {
      Move move = changes.get(i);
      var plan = plans.findByOwnerUserIdAndPlanDate(user, move.beforeDate()).orElseThrow();
      plans.saveAndFlush(
          new WorkoutPlan(user, move.afterDate(), plan.getRoutine(), clock.instant()));
      plans.delete(plan);
      plans.flush();
    }
    return new PostponeResult(java.util.List.copyOf(changes));
  }

  private BigDecimal weight(UUID userId, String accessToken) {
    try {
      JsonNode me =
          identity
              .get()
              .uri("/api/v1/users/me")
              .headers(h -> h.setBearerAuth(accessToken))
              .retrieve()
              .body(JsonNode.class);
      if (me == null
          || !userId.toString().equals(me.path("id").asText())
          || !me.path("profile").path("weightKg").isNumber()) return null;
      return me.path("profile").path("weightKg").decimalValue();
    } catch (RestClientException e) {
      // identity가 잠시 불가해도 계획과 예상 시간은 조회할 수 있다.
      return null;
    }
  }
}
