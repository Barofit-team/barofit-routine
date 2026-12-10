-- 추천 루틴 종목 조합 다양화(#49)를 위한 종목 메타데이터.
-- 추천은 템플릿을 틀(슬롯)로 쓰고 슬롯마다 같은 분류·측정 방식의 종목을 다시 채운다.
--
-- difficulty     : 이 난이도 이상의 루틴 슬롯에만 들어갈 수 있다. READY 템플릿에 처음 등장하는 난이도를 기본값으로 두고
--                  푸시업·사이드 플랭크는 일반적인 운동 난이도에 맞춰 중급으로 올렸다(2026-12-10 결정).
-- recommendable  : 자동 조합 후보 여부. AI가 자세까지 판별하는 종목만 true다.
--                  점프 스쿼트·리버스 크런치·플러터킥·버피·싯업은 pose 분석기가 횟수만 세고 자세 평가가 unknown인
--                  실험 버전이라 false로 둔다. READY가 아닌 종목도 false다.
--                  카탈로그 노출(CatalogVisibility)과 기존 템플릿·사용자 루틴은 바꾸지 않는다.
-- target_*       : 다른 종목으로 바뀐 슬롯에 쓰는 난이도별 기본 목표(REPS=횟수, DURATION=초).
--                  READY 템플릿 목표의 중앙값을 기준으로 난이도가 오를수록 커지게 맞췄다.
--                  종목 난이도보다 낮은 난이도의 목표는 NULL이다.

ALTER TABLE routine.exercise
    ADD COLUMN difficulty VARCHAR(20),
    ADD COLUMN recommendable BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN target_beginner INTEGER,
    ADD COLUMN target_intermediate INTEGER,
    ADD COLUMN target_advanced INTEGER,
    ADD CONSTRAINT ck_exercise_difficulty
        CHECK (difficulty IS NULL OR difficulty IN ('BEGINNER', 'INTERMEDIATE', 'ADVANCED')),
    ADD CONSTRAINT ck_exercise_targets_positive
        CHECK ((target_beginner IS NULL OR target_beginner > 0)
           AND (target_intermediate IS NULL OR target_intermediate > 0)
           AND (target_advanced IS NULL OR target_advanced > 0)),
    -- 자동 조합 후보는 난이도와 자기 난이도 이상의 목표를 모두 가져야 한다.
    ADD CONSTRAINT ck_exercise_recommendable_complete
        CHECK (NOT recommendable OR (
            difficulty IS NOT NULL
            AND target_advanced IS NOT NULL
            AND (difficulty = 'ADVANCED' OR target_intermediate IS NOT NULL)
            AND (difficulty <> 'BEGINNER' OR target_beginner IS NOT NULL)));

UPDATE routine.exercise e
SET difficulty = v.difficulty,
    recommendable = v.recommendable AND e.assessment_status = 'READY' AND e.active,
    target_beginner = v.b,
    target_intermediate = v.i,
    target_advanced = v.a,
    updated_at = CURRENT_TIMESTAMP
FROM (VALUES
    -- id,                     난이도,         후보,  초급, 중급, 고급
    ('bird-dog',              'BEGINNER',     TRUE,  8,    12,   15),
    ('superman',              'BEGINNER',     TRUE,  10,   12,   15),
    ('dead-bug',              'BEGINNER',     TRUE,  8,    10,   12),
    ('plank',                 'BEGINNER',     TRUE,  20,   40,   45),
    ('glute-bridge',          'BEGINNER',     TRUE,  10,   15,   20),
    ('squat',                 'BEGINNER',     TRUE,  8,    20,   25),
    ('standing-calf-raise',   'BEGINNER',     TRUE,  12,   18,   20),
    ('side-lying-leg-raise',  'BEGINNER',     TRUE,  10,   12,   15),
    ('split-squat',           'BEGINNER',     TRUE,  8,    10,   12),
    ('incline-push-up',       'BEGINNER',     TRUE,  8,    12,   15),
    ('jumping-jack',          'BEGINNER',     TRUE,  15,   25,   30),
    ('mountain-climber',      'BEGINNER',     TRUE,  16,   20,   24),
    ('push-up',               'INTERMEDIATE', TRUE,  NULL, 10,   12),
    ('side-plank',            'INTERMEDIATE', TRUE,  NULL, 30,   40),
    ('lunge',                 'INTERMEDIATE', TRUE,  NULL, 10,   12),
    ('leg-raise',             'INTERMEDIATE', TRUE,  NULL, 10,   12),
    ('pike-push-up',          'INTERMEDIATE', TRUE,  NULL, 8,    10),
    ('bulgarian-split-squat', 'ADVANCED',     TRUE,  NULL, NULL, 10),
    -- AI 자세 평가 미지원(실험 카운터) — 난이도·목표는 기록만 하고 자동 조합 후보에서 제외
    ('reverse-crunch',        'BEGINNER',     FALSE, 8,    10,   15),
    ('sit-up',                'BEGINNER',     FALSE, 10,   12,   15),
    ('flutter-kick',          'BEGINNER',     FALSE, 8,    10,   12),
    ('jump-squat',            'INTERMEDIATE', FALSE, NULL, 10,   12),
    ('burpee',                'ADVANCED',     FALSE, NULL, NULL, 10)
) AS v(id, difficulty, recommendable, b, i, a)
WHERE e.id = v.id;
