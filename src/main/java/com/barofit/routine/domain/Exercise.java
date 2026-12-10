package com.barofit.routine.domain;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Entity
@org.hibernate.annotations.BatchSize(size = 50)
@Table(name = "exercise", schema = "routine")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Exercise {
  @Version private long version;

  @Id
  @Column(length = 50)
  private String id;

  @Column(nullable = false, length = 100)
  private String name;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 20)
  private RoutineCategory category;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 20)
  private Equipment equipment;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 20)
  private AssessmentStatus assessmentStatus;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 20)
  private MeasurementType measurementType;

  @Column(nullable = false, columnDefinition = "text")
  private String description;

  @Column(nullable = false, columnDefinition = "text")
  private String preparation;

  @Column(nullable = false, columnDefinition = "text")
  private String instructions;

  @Column(nullable = false, columnDefinition = "text")
  private String precautions;

  @Column(nullable = false, columnDefinition = "text")
  private String introTtsText;

  @Column(nullable = false)
  private int displayOrder;

  @Column(nullable = false)
  private boolean active;

  /** 이 난이도 이상의 루틴 슬롯에만 자동 조합될 수 있다. null이면 자동 조합 대상이 아니다. */
  @Enumerated(EnumType.STRING)
  @Column(length = 20)
  private Difficulty difficulty;

  /** AI가 자세까지 판별하는 종목만 true. 카탈로그 노출(CatalogVisibility)과는 별개다. */
  @Column(nullable = false)
  private boolean recommendable;

  private Integer targetBeginner;
  private Integer targetIntermediate;
  private Integer targetAdvanced;

  /** 자동 조합된 슬롯에 쓰는 난이도별 기본 목표(REPS=횟수, DURATION=초). 없으면 null. */
  public Integer defaultTarget(Difficulty level) {
    return switch (level) {
      case BEGINNER -> targetBeginner;
      case INTERMEDIATE -> targetIntermediate;
      case ADVANCED -> targetAdvanced;
    };
  }

  @ElementCollection
  @CollectionTable(
      name = "exercise_discomfort_area",
      schema = "routine",
      joinColumns = @JoinColumn(name = "exercise_id"))
  @Column(name = "area", nullable = false, length = 20)
  @org.hibernate.annotations.BatchSize(size = 50)
  private Set<String> discomfortAreas = new HashSet<>();

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  public void manage(
      String name,
      String description,
      String preparation,
      String instructions,
      String precautions,
      String introTtsText,
      AssessmentStatus assessmentStatus,
      boolean active,
      Set<String> areas) {
    this.name = name;
    this.description = description;
    this.preparation = preparation;
    this.instructions = instructions;
    this.precautions = precautions;
    this.introTtsText = introTtsText;
    this.assessmentStatus = assessmentStatus;
    this.active = active;
    this.discomfortAreas.clear();
    this.discomfortAreas.addAll(areas);
    this.updatedAt = Instant.now();
  }
}
