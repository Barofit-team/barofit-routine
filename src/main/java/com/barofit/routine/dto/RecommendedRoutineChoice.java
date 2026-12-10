package com.barofit.routine.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;

/** 추천 카드에서 고른 종목 조합. 추천 응답의 template.id와 exercises[].id·exerciseId를 그대로 보낸다. */
@Schema(name = "RecommendedRoutineChoice")
public record RecommendedRoutineChoice(
    @NotNull UUID templateId, @NotEmpty @Size(max = 20) List<@Valid @NotNull Pick> exercises) {

  @Schema(name = "RecommendedRoutinePick")
  public record Pick(
      @Schema(description = "추천 응답 exercises[].id (템플릿 슬롯 ID)") @NotNull UUID slotId,
      @Schema(description = "추천 응답 exercises[].exerciseId") @NotBlank String exerciseId) {}
}
