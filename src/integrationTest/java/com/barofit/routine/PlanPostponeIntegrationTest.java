package com.barofit.routine;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.barofit.routine.application.*;
import com.barofit.routine.repository.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

@RoutineIntegrationTest
@org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
@org.springframework.test.context.TestPropertySource(
    properties = "barofit.engagement.internal-token=test-internal")
class PlanPostponeIntegrationTest {
  @Autowired WorkoutPlanService service;
  @Autowired org.springframework.test.web.servlet.MockMvc mvc;
  @Autowired WorkoutPlanRepository plans;
  @Autowired JdbcTemplate db;
  @MockitoBean Clock clock;
  HttpServer server;
  UUID user;
  LocalDate monday = LocalDate.of(2026, 12, 7);
  String completed = "[]";
  UUID lower = UUID.fromString("00000000-0000-0000-0000-000000000004");

  @BeforeEach
  void setup() throws Exception {
    user = UUID.randomUUID();
    Clock fixed = Clock.fixed(Instant.parse("2026-12-07T00:00:00Z"), ZoneId.of("Asia/Seoul"));
    when(clock.instant()).thenReturn(fixed.instant());
    when(clock.getZone()).thenReturn(fixed.getZone());
    when(clock.withZone(any())).thenAnswer(i -> fixed.withZone(i.getArgument(0)));
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v1/workout-sessions/weekly-progress",
        e -> {
          byte[] body = ("{\"completedDates\":" + completed + "}").getBytes(StandardCharsets.UTF_8);
          e.getResponseHeaders().add("Content-Type", "application/json");
          e.sendResponseHeaders(200, body.length);
          try (var out = e.getResponseBody()) {
            out.write(body);
          }
        });
    server.start();
    ReflectionTestUtils.setField(
        service, "workoutBaseUrl", "http://127.0.0.1:" + server.getAddress().getPort());
  }

  @AfterEach
  void cleanup() {
    server.stop(0);
    db.update("DELETE FROM routine.workout_plan WHERE owner_user_id=?", user);
  }

  void assign(int day) {
    service.assign(user, monday.plusDays(day), lower, "token");
  }

  List<WorkoutPlanService.Move> preview(int... indexes) {
    return Arrays.stream(indexes)
        .mapToObj(i -> {
          var day = service.date(user, monday.plusDays(i), "token");
          return new WorkoutPlanService.Move(
              day.date(),
              day.date().plusDays(1),
              day.routine().id(),
              day.routine().name(),
              day.planId(),
              day.version());
        })
        .toList();
  }

  WorkoutPlanService.PostponeResult save(List<WorkoutPlanService.Move> moves) {
    var first = moves.getFirst();
    return service.postpone(
        user, first.beforeDate(), first.planId(), first.version(), moves, "token");
  }

  @Test
  void internalPlanLookupRequiresSecretAndReturnsPersistedPlan() throws Exception {
    assign(0);
    String path = "/internal/engagement-plans/" + user + "/" + monday;
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.status()
                .isForbidden());
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)
                .header("X-Internal-Token", "wrong"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.status()
                .isForbidden());
    mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path)
                .header("X-Internal-Token", "test-internal"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                    "$.routineId")
                .value(lower.toString()))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                    "$.canPostpone")
                .value(true));
  }

  @Test
  void atomicallyCascadesAndDuplicateConfirmationDoesNotShiftAgain() {
    assign(0);
    assign(1);
    assign(2);
    assign(4);
    var moves = preview(0, 1, 2);
    var response = save(moves);
    assertThat(response.changes()).isEqualTo(moves);
    assertThat(service.date(user, monday, "token").routine()).isNull();
    for (int i : new int[] {1, 2, 3, 4})
      assertThat(service.date(user, monday.plusDays(i), "token").routine().id()).isEqualTo(lower);
    assertThatThrownBy(() -> save(moves)).isInstanceOf(RoutineException.class);
    assertThat(
            plans.findByOwnerUserIdAndPlanDateBetweenOrderByPlanDateAsc(
                user, monday, monday.plusDays(6)))
        .hasSize(4);
  }

  @Test
  void completedDayOrChangedPreviewRollsBackEveryAssignment() {
    assign(0);
    assign(1);
    var moves = preview(0, 1);
    completed = "[\"2026-12-08\"]";
    assertThatThrownBy(() -> save(moves)).isInstanceOf(RoutineException.class);
    assertThat(service.date(user, monday, "token").routine()).isNotNull();
    assertThat(service.date(user, monday.plusDays(2), "token").routine()).isNull();
    completed = "[]";
    service.assign(
        user, monday.plusDays(1), UUID.fromString("00000000-0000-0000-0000-000000000001"), "token");
    assertThatThrownBy(() -> save(moves)).isInstanceOf(RoutineException.class);
    assertThat(service.date(user, monday, "token").routine()).isNotNull();
  }

  @Test
  void sundayAndFullWeekCannotMoveAndForeignUserCannotMoveMyPlan() {
    for (int i = 0; i < 7; i++) assign(i);
    var first = preview(0);
    assertThatThrownBy(() -> save(first)).isInstanceOf(RoutineException.class);
    var sunday = preview(6);
    assertThatThrownBy(() -> save(sunday)).isInstanceOf(RoutineException.class);
    var m = first.getFirst();
    assertThatThrownBy(() ->
            service.postpone(
                UUID.randomUUID(), m.beforeDate(), m.planId(), m.version(), first, "token"))
        .isInstanceOf(RoutineException.class);
  }

  @Test
  void workoutOutageDoesNotMoveAnything() {
    assign(0);
    var moves = preview(0);
    server.stop(0);
    assertThatThrownBy(() -> save(moves)).isInstanceOf(RoutineException.class);
    assertThat(service.date(user, monday, "token").routine()).isNotNull();
    assertThat(service.date(user, monday.plusDays(1), "token").routine()).isNull();
  }
}
