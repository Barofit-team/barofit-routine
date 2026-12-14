package com.barofit.routine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.barofit.routine.application.RoutineException;
import com.barofit.routine.application.RoutineService;
import com.barofit.routine.dto.RoutineRequests.Create;
import jakarta.persistence.EntityManagerFactory;
import java.util.UUID;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

@RoutineIntegrationTest
@TestPropertySource(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
class RoutineDetailQueryBudgetTest {
  private static final UUID TEMPLATE = UUID.fromString("00000000-0000-0000-0000-000000000001");
  @Autowired RoutineService service;
  @Autowired EntityManagerFactory factory;
  private Statistics statistics;

  @BeforeEach
  void statistics() {
    statistics = factory.unwrap(SessionFactory.class).getStatistics();
    statistics.clear();
  }

  @Test
  void ownedDetailLoadsFullOrderedSnapshotWithinTwoQueries() {
    UUID owner = UUID.randomUUID();
    var created = service.create(owner, new Create(TEMPLATE, null));
    statistics.clear();
    var detail = service.detail(owner, created.id());
    assertThat(detail).isEqualTo(created);
    assertThat(detail.exercises()).hasSize(3);
    assertThat(detail.exercises().stream().mapToInt(e -> e.sets().size()).sum())
        .isEqualTo(created.exercises().stream().mapToInt(e -> e.sets().size()).sum());
    assertThat(statistics.getPrepareStatementCount()).isLessThanOrEqualTo(2);
  }

  @Test
  void templateDetailAlsoHasBoundedQueriesAndPreservesOwnership() {
    statistics.clear();
    var template = service.template(TEMPLATE);
    assertThat(template.exercises()).hasSize(3);
    assertThat(statistics.getPrepareStatementCount()).isLessThanOrEqualTo(2);
    UUID owner = UUID.randomUUID();
    var created = service.create(owner, new Create(TEMPLATE, null));
    assertThatThrownBy(() -> service.detail(UUID.randomUUID(), created.id()))
        .isInstanceOf(RoutineException.class);
  }
}
