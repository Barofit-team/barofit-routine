package com.barofit.routine.controller;

import com.barofit.routine.repository.WorkoutPlanRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/internal/engagement-plans")
public class EngagementPlanController {
  private final WorkoutPlanRepository plans;
  private final String token;

  public EngagementPlanController(
      WorkoutPlanRepository plans, @Value("${barofit.engagement.internal-token:}") String token) {
    this.plans = plans;
    this.token = token;
  }

  public record Plan(UUID routineId, String routineName, String version, boolean canPostpone) {}

  @org.springframework.transaction.annotation.Transactional(readOnly = true)
  @GetMapping("/{user}/{date}")
  public Plan get(
      @PathVariable UUID user,
      @PathVariable LocalDate date,
      @RequestHeader(value = "X-Internal-Token", defaultValue = "") String provided) {
    if (token.isBlank()
        || !MessageDigest.isEqual(
            token.getBytes(StandardCharsets.UTF_8), provided.getBytes(StandardCharsets.UTF_8)))
      throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    var p = plans.findByOwnerUserIdAndPlanDate(user, date);
    if (p.isEmpty()) return new Plan(null, null, null, false);
    LocalDate end =
        date.with(java.time.temporal.TemporalAdjusters.nextOrSame(java.time.DayOfWeek.SUNDAY));
    boolean room = false;
    for (LocalDate d = date.plusDays(1); !d.isAfter(end); d = d.plusDays(1))
      if (plans.findByOwnerUserIdAndPlanDate(user, d).isEmpty()) {
        room = true;
        break;
      }
    return new Plan(
        p.get().getRoutine().getId(),
        p.get().getRoutine().getName(),
        p.get().getId() + ":" + p.get().getVersion(),
        room);
  }
}
