-- ============================================================
-- 选课决策 Agent · 数据底座扩展（M1）
-- 执行方式：mysql -uroot -p < sql/agent_extension.sql
-- 可重复执行：建表用 IF NOT EXISTS；student.policy_version 先查
--   information_schema 再决定是否 ALTER，避免重复执行报 Duplicate column。
-- ★ 排序规则统一 utf8mb4_general_ci（与 schema.sql 建的旧表一致）：
--   MySQL 8 默认 utf8mb4_0900_ai_ci，和新表做字符串 JOIN（如 policy.grade = student.grade）
--   会报 1267 Illegal mix of collations。建表时显式指定，不依赖库默认值。
-- 主键沿用项目约定：BIGINT 且无 AUTO_INCREMENT，由应用侧生成
--   （见 schema.sql 头部：MyBatis-Plus assign_id / gen-data 手动连续 ID）。
-- 不改动既有 4 张表结构（仅 student 新增一列），不影响并发与压测链路。
-- ============================================================

USE course_selection;

-- 1) 学生关联培养方案版本。
--    版本隔离的业务含义：学校修订培养方案后，新生按新版、在读生仍按入学版本，
--    所以"版本"挂在学生身上（student.policy_version），而不是只挂在规则表里。
SET @has_policy_version := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE()
    AND TABLE_NAME = 'student'
    AND COLUMN_NAME = 'policy_version'
);
SET @ddl := IF(@has_policy_version = 0,
  'ALTER TABLE student ADD COLUMN policy_version VARCHAR(32) NULL COMMENT ''培养方案版本（对应 graduation_policy.policy_version）''',
  'SELECT ''student.policy_version already exists'' AS info');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 1b) 课程语义信息（M3）：简介 + 标签，供 LLM 理解"探索性/规范性"等模糊偏好。
--     ★ 只是给 LLM 的语义参考，不是硬约束；标签可能缺失/宽泛，最终判断仍由 LLM 做。
--     ★ 不改既有列、不影响并发写链路；幂等（列已存在则跳过）。
SET @has_course_desc := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'course' AND COLUMN_NAME = 'description'
);
SET @ddl := IF(@has_course_desc = 0,
  'ALTER TABLE course ADD COLUMN description VARCHAR(255) NULL COMMENT ''课程简介（M3 语义信息）''',
  'SELECT ''course.description already exists'' AS info');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @has_course_tags := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'course' AND COLUMN_NAME = 'tags'
);
SET @ddl := IF(@has_course_tags = 0,
  'ALTER TABLE course ADD COLUMN tags VARCHAR(128) NULL COMMENT ''课程标签，逗号分隔（M3 语义信息）''',
  'SELECT ''course.tags already exists'' AS info');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 2) 课程类别。
--    v1 每门课一个主类别（超出/多归属列 P2，不在这里预留多对多）。
--    "已修/缺口"必须知道一门课算哪个类别——没有它，学分只能算总数、算不出分类缺口。
CREATE TABLE IF NOT EXISTS course_category (
  course_id      BIGINT       NOT NULL PRIMARY KEY COMMENT '即 course.id，不是自增主键',
  category_code  VARCHAR(32)  NOT NULL COMMENT 'MAJOR_REQUIRED/MAJOR_ELECTIVE/GENERAL/PUBLIC_ELECTIVE',
  category_name  VARCHAR(64)  NOT NULL COMMENT '展示名',
  KEY idx_category_code (category_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='课程归属类别（M1 数据底座）';

-- 3) 已修记录（历史成绩）。
--    ★ 与 selection 严格分开：selection 只表示"本学期已选"，异步落库、未结课，
--      不代表修完；已修只认这张表里 pass_status=1 的记录。
--    ★ 学分口径（红线，CreditProgressCalculator 单测覆盖）：
--      1) 只有 pass_status=1 计入；2) 同 student+course 多次通过只计一次；
--      3) pass_status=0 挂科保留可见但不计；4) record_type=3 免修通过同样计入。
--    ★ 唯一键带 semester+record_type：允许"挂科后重修"或"刷分重修"产生多条同课记录，
--      但同一学期同一类型不会重复生成（也是 gen-data 幂等的防线）。
CREATE TABLE IF NOT EXISTS student_credit_progress (
  id             BIGINT       NOT NULL PRIMARY KEY,
  student_id     BIGINT       NOT NULL,
  course_id      BIGINT       NOT NULL,
  semester       VARCHAR(16)  NOT NULL COMMENT '如 2024-2025-1',
  score          DECIMAL(5,2) NULL COMMENT '成绩；免修可为 NULL',
  pass_status    TINYINT      NOT NULL COMMENT '1 通过 / 0 未通过',
  credit_earned  INT          NOT NULL DEFAULT 0 COMMENT '通过时=课程学分，未通过=0',
  record_type    TINYINT      NOT NULL DEFAULT 1 COMMENT '1 正常 / 2 重修 / 3 免修',
  created_at     DATETIME     DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY uk_student_course_term (student_id, course_id, semester, record_type),
  KEY idx_student_pass (student_id, pass_status),
  KEY idx_student_course (student_id, course_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='已修课程与成绩（M1 数据底座）';

-- 4) 毕业要求规则。
--    匹配键 = policy_version + grade + major；grade/major 允许 'ALL' 通配，
--    精确匹配优先于通配；匹配不到必须显式报错，不得用默认值兜底（PolicyMatcher 负责）。
CREATE TABLE IF NOT EXISTS graduation_policy (
  id                BIGINT       NOT NULL PRIMARY KEY,
  policy_version    VARCHAR(32)  NOT NULL,
  grade             VARCHAR(16)  NOT NULL COMMENT '对齐 student.grade；ALL=通用',
  major             VARCHAR(64)  NOT NULL COMMENT '对齐 student.major；ALL=通用',
  category_code     VARCHAR(32)  NOT NULL COMMENT '类别；TOTAL=总学分伪类别',
  required_credits  INT          NOT NULL,
  source_note       VARCHAR(255) NULL COMMENT '规则来源说明；Demo 规则必须标注',
  UNIQUE KEY uk_policy (policy_version, grade, major, category_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='培养方案要求（M1 数据底座）';

-- 5) Agent 审计（只追加，不允许工具层修改）。
--    M1 只建表，写入逻辑在 M2（网关/工具层统一落）；params_digest 存摘要不存原文。
CREATE TABLE IF NOT EXISTS agent_audit_log (
  id             BIGINT       NOT NULL PRIMARY KEY,
  trace_id       VARCHAR(64)  NOT NULL,
  session_id     VARCHAR(64)  NOT NULL,
  student_id     BIGINT       NOT NULL,
  intent         VARCHAR(32)  NULL,
  tool_name      VARCHAR(64)  NULL,
  params_digest  VARCHAR(255) NULL COMMENT '参数摘要，不存敏感原文',
  result_code    VARCHAR(32)  NULL,
  latency_ms     INT          NULL,
  degraded       TINYINT(1)   NOT NULL DEFAULT 0 COMMENT 'Jev/LLM 降级标记',
  created_at     DATETIME     DEFAULT CURRENT_TIMESTAMP,
  KEY idx_session_time (session_id, created_at),
  KEY idx_student_time (student_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='Agent 审计（M1 建表，M2 写入）';
