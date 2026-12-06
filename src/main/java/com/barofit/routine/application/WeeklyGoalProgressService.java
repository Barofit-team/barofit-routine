package com.barofit.routine.application;

import java.net.http.HttpClient;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

@Service
public class WeeklyGoalProgressService {
  private final RestClient identity;
  private final RestClient workout;

  public WeeklyGoalProgressService(
      @Value("${barofit.identity.base-url:http://localhost:3004}") String identityBaseUrl,
      @Value("${barofit.workout.base-url:http://localhost:3006}") String workoutBaseUrl) {
    var factory =
        new JdkClientHttpRequestFactory(
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
    factory.setReadTimeout(Duration.ofSeconds(3));
    identity = RestClient.builder().baseUrl(identityBaseUrl).requestFactory(factory).build();
    workout = RestClient.builder().baseUrl(workoutBaseUrl).requestFactory(factory).build();
  }

  public record Result(
      LocalDate weekStart,
      int weeklyGoal,
      int completedCount,
      int goalProgress,
      List<LocalDate> completedDates,
      int streakWeeks) {}

  public Result get(UUID userId, LocalDate weekStart, String accessToken) {
    if (weekStart.getDayOfWeek() != DayOfWeek.MONDAY)
      throw new RoutineException(RoutineErrorCode.INVALID_PLAN);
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
    if (me == null || !userId.toString().equals(me.path("id").asText()))
      throw new RoutineException(RoutineErrorCode.PROFILE_UNAVAILABLE);
    JsonNode profileGoal = me.path("profile").path("weeklyWorkoutDays");
    if (!me.path("isOnboarded").asBoolean() || !profileGoal.isInt())
      throw new RoutineException(RoutineErrorCode.ONBOARDING_REQUIRED);
    JsonNode state;
    try {
      state =
          workout
              .get()
              .uri("/api/v1/workout-sessions/engagement")
              .headers(h -> h.setBearerAuth(accessToken))
              .retrieve()
              .body(JsonNode.class);
    } catch (RestClientException e) {
      throw new RoutineException(RoutineErrorCode.WORKOUT_UNAVAILABLE);
    }
    if (state == null || !state.path("weeks").isArray())
      throw new RoutineException(RoutineErrorCode.WORKOUT_UNAVAILABLE);
    for (JsonNode week : state.path("weeks")) {
      if (!weekStart.toString().equals(week.path("weekStart").asText())) continue;
      var dates = new java.util.ArrayList<LocalDate>();
      week.path("completedDates").forEach(d -> dates.add(LocalDate.parse(d.asText())));
      int goal = week.path("weeklyGoal").asInt();
      int actual = week.path("actualDays").asInt();
      return new Result(
          weekStart,
          goal,
          actual,
          Math.min(goal, actual + week.path("bonusDays").asInt()),
          List.copyOf(dates),
          state.path("streakWeeks").asInt());
    }
    throw new RoutineException(RoutineErrorCode.INVALID_PLAN);
  }
}
