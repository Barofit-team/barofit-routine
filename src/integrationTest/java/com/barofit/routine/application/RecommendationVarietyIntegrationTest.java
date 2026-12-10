package com.barofit.routine.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.barofit.routine.RoutineIntegrationTest;
import com.barofit.routine.domain.*;
import com.barofit.routine.repository.ExerciseRepository;
import com.barofit.routine.repository.RoutineRepository;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

/** 실제 시드(V1~V19) 위에서 추천 종목 조합이 날마다 바뀌고 AI 판별 종목만 쓰는지 확인한다. */
@RoutineIntegrationTest
class RecommendationVarietyIntegrationTest {
  private static final Set<String> NOT_ASSESSED =
      Set.of("jump-squat", "reverse-crunch", "flutter-kick", "burpee", "sit-up");
  private static final LocalDate DAY = LocalDate.of(2026, 12, 10);

  @Autowired RoutineRepository routines;
  @Autowired ExerciseRepository exercises;
  @Autowired TemplateRecommendationService service;
  @Autowired JdbcTemplate db;
  @Autowired org.springframework.transaction.support.TransactionTemplate tx;

  HttpServer identity;
  UUID user;
  String profile;

  @BeforeEach
  void setup() throws Exception {
    user = UUID.randomUUID();
    profile =
        "{\"goal\":\"ENDURANCE\",\"experienceLevel\":\"BEGINNER\",\"weeklyWorkoutDays\":3,\"discomfortAreas\":[\"NONE\"],\"weightKg\":65}";
    identity = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    identity.createContext(
        "/api/v1/users/me",
        e -> {
          byte[] body =
              ("{\"id\":\"" + user + "\",\"isOnboarded\":true,\"profile\":" + profile + "}")
                  .getBytes(StandardCharsets.UTF_8);
          e.getResponseHeaders().add("Content-Type", "application/json");
          e.sendResponseHeaders(200, body.length);
          try (var out = e.getResponseBody()) {
            out.write(body);
          }
        });
    identity.start();
    ReflectionTestUtils.setField(
        service,
        "identity",
        RestClient.builder()
            .baseUrl("http://127.0.0.1:" + identity.getAddress().getPort())
            .build());
  }

  @AfterEach
  void cleanup() {
    identity.stop(0);
    db.update("DELETE FROM routine.workout_plan WHERE owner_user_id=?", user);
    db.update("DELETE FROM routine.routine WHERE owner_user_id=?", user);
  }

  @Test
  void beginnerCombinationsRotateDailyAndUseOnlyAssessableBeginnerExercises() {
    tx.executeWithoutResult(status -> {
      var templates = routines.findByTypeOrderByCreatedAtAscIdAsc(RoutineType.TEMPLATE);
      var pool = exercises.findByActiveTrueOrderByDisplayOrderAsc();
      var p = new TemplateRecommendationService.Profile("ENDURANCE", "BEGINNER", 3, Set.of());
      Set<List<String>> combos = new HashSet<>();
      for (int i = 0; i < 14; i++) {
        var result =
            TemplateRecommendationService.select(
                p,
                templates,
                BigDecimal.valueOf(65),
                pool,
                new RoutineComposer.Context(user, DAY.plusDays(i), Set.of()),
                Set.of());
        assertThat(result.recommendations()).hasSize(3);
        assertThat(result.recommendations().stream().map(r -> r.template().category()))
            .doesNotHaveDuplicates();
        for (var r : result.recommendations()) {
          var ids = r.template().exercises().stream().map(e -> e.exerciseId()).toList();
          assertThat(ids).doesNotHaveDuplicates().doesNotContainAnyElementsOf(NOT_ASSESSED);
          assertThat(r.template().exercises()).hasSizeGreaterThanOrEqualTo(1);
          assertThat(r.estimatedKcal()).isPositive();
          for (String id : ids)
            assertThat(exercises.findById(id).orElseThrow().getDifficulty())
                .isEqualTo(Difficulty.BEGINNER);
          combos.add(ids);
        }
      }
      // 고정 템플릿이면 14일 동안 3개 조합뿐이다.
      assertThat(combos).hasSizeGreaterThan(10);
    });
  }

  @Test
  void categoryDoneYesterdayIsPushedBehindOtherCategories() {
    tx.executeWithoutResult(status -> {
      var templates = routines.findByTypeOrderByCreatedAtAscIdAsc(RoutineType.TEMPLATE);
      var p = new TemplateRecommendationService.Profile("ENDURANCE", "BEGINNER", 3, Set.of());
      var result =
          TemplateRecommendationService.select(
              p,
              templates,
              null,
              exercises.findByActiveTrueOrderByDisplayOrderAsc(),
              new RoutineComposer.Context(user, DAY, Set.of()),
              Set.of(RoutineCategory.CARDIO));
      assertThat(result.recommendations().stream().map(r -> r.template().category().name()))
          .containsExactly("FULL_BODY", "LOWER_BODY", "CORE");
    });
  }

  @Test
  void choosingARecommendationSavesADateScopedRoutineWithTheChosenExercises() {
    var recommendation =
        tx.execute(status ->
            TemplateRecommendationService.select(
                    new TemplateRecommendationService.Profile("ENDURANCE", "BEGINNER", 3, Set.of()),
                    routines.findByTypeOrderByCreatedAtAscIdAsc(RoutineType.TEMPLATE),
                    null,
                    exercises.findByActiveTrueOrderByDisplayOrderAsc(),
                    new RoutineComposer.Context(user, DAY, Set.of()),
                    Set.of())
                .recommendations()
                .getFirst());
    var picks =
        recommendation.template().exercises().stream()
            .map(e -> Map.entry(e.id(), e.exerciseId()))
            .toList();

    var day = service.choose(user, DAY, recommendation.template().id(), picks, "token");

    assertThat(day.planId()).isNotNull();
    assertThat(day.routine().type()).isEqualTo(RoutineType.USER);
    assertThat(day.routine().templateId()).isEqualTo(recommendation.template().id());
    assertThat(day.routine().exercises().stream().map(e -> e.exerciseId()).toList())
        .isEqualTo(picks.stream().map(Map.Entry::getValue).toList());
    assertThat(
            day.routine().exercises().stream()
                .flatMap(e -> e.sets().stream())
                .map(s -> s.targetReps() == null ? s.targetDurationSeconds() : s.targetReps())
                .collect(Collectors.toList()))
        .isEqualTo(
            recommendation.template().exercises().stream()
                .flatMap(e -> e.sets().stream())
                .map(s -> s.targetReps() == null ? s.targetDurationSeconds() : s.targetReps())
                .toList());
    assertThat(
            db.queryForObject(
                "SELECT date_scoped FROM routine.routine WHERE id=?",
                Boolean.class,
                day.routine().id()))
        .isTrue();
  }

  @Test
  void choosingAnExerciseWithoutAiPostureAssessmentIsRejected() {
    // 220 고급 코어 컨트롤: leg-raise, reverse-crunch, flutter-kick, plank
    UUID advancedCore = UUID.fromString("00000000-0000-0000-0000-000000000220");
    profile =
        "{\"goal\":\"POSTURE\",\"experienceLevel\":\"ADVANCED\",\"weeklyWorkoutDays\":4,\"discomfortAreas\":[\"NONE\"]}";
    var slots =
        tx.execute(status ->
            routines.findById(advancedCore).orElseThrow().getExercises().stream()
                .map(e -> Map.entry(e.getId(), e.getExercise().getId()))
                .toList());
    assertThat(slots.stream().map(Map.Entry::getValue)).contains("reverse-crunch");
    assertThatThrownBy(() -> service.choose(user, DAY, advancedCore, slots, "token"))
        .isInstanceOf(RoutineException.class);

    var assessable = slots.stream().filter(s -> !NOT_ASSESSED.contains(s.getValue())).toList();
    assertThat(service.choose(user, DAY, advancedCore, assessable, "token").planId()).isNotNull();
  }

  @Test
  void beginnerCannotChooseAnIntermediateTemplate() {
    UUID intermediate = UUID.fromString("00000000-0000-0000-0000-000000000207");
    var slots =
        tx.execute(status ->
            routines.findById(intermediate).orElseThrow().getExercises().stream()
                .map(e -> Map.entry(e.getId(), e.getExercise().getId()))
                .toList());
    assertThatThrownBy(() -> service.choose(user, DAY, intermediate, slots, "token"))
        .isInstanceOf(RoutineException.class);
  }
}
