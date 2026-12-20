CREATE TABLE IF NOT EXISTS login_attempts (
  attempt_key VARCHAR(64) PRIMARY KEY,
  failures INT NOT NULL,
  expires_at TIMESTAMP NOT NULL
);

CREATE TABLE IF NOT EXISTS revoked_sessions (
  session_id VARCHAR(36) PRIMARY KEY,
  expires_at TIMESTAMP NOT NULL
);

CREATE TABLE IF NOT EXISTS write_receipts (
  receipt_key VARCHAR(64) PRIMARY KEY,
  body_hash VARCHAR(64) NOT NULL,
  resource_id VARCHAR(60),
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  INDEX idx_write_receipts_created_at (created_at)
);

CREATE TABLE IF NOT EXISTS calendar_years (
  calendar_year INT PRIMARY KEY,
  source VARCHAR(1000) NOT NULL,
  holidays_json LONGTEXT NOT NULL,
  synced_at TIMESTAMP NOT NULL,
  revision BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS users (
  id VARCHAR(30) PRIMARY KEY,
  name VARCHAR(30) NOT NULL,
  phone VARCHAR(20),
  gender VARCHAR(8),
  id_number VARCHAR(18),
  department VARCHAR(40) NOT NULL,
  role ENUM('ADMIN','FOUNDER','SHAREHOLDER','PARTNER','OPERATIONS_PARTNER','RESOURCE_PARTNER','DEPT_MANAGER','TEAM_LEAD','EMPLOYEE') NOT NULL,
  avatar VARCHAR(10),
  avatar_data LONGTEXT,
  avatar_storage_key VARCHAR(255),
  avatar_mime VARCHAR(64),
  avatar_sha256 VARCHAR(64),
  color VARCHAR(10),
  password_hash VARCHAR(100) NOT NULL,
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  auth_version BIGINT NOT NULL DEFAULT 0
  ,direct_reviewer_id VARCHAR(30)
  ,UNIQUE KEY uk_users_id_number (id_number)
);

SET @pandora_reviewer_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'users' AND column_name = 'direct_reviewer_id') = 0,
  'ALTER TABLE users ADD COLUMN direct_reviewer_id VARCHAR(30)', 'SELECT 1');
PREPARE pandora_reviewer_stmt FROM @pandora_reviewer_ddl;
EXECUTE pandora_reviewer_stmt;
DEALLOCATE PREPARE pandora_reviewer_stmt;

SET @pandora_shareholder_role_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'users' AND column_name = 'role' AND (column_type NOT LIKE '%SHAREHOLDER%' OR column_type NOT LIKE '%PARTNER%' OR column_type NOT LIKE '%OPERATIONS_PARTNER%' OR column_type NOT LIKE '%RESOURCE_PARTNER%')) > 0,
  'ALTER TABLE users MODIFY COLUMN role ENUM(''ADMIN'',''FOUNDER'',''SHAREHOLDER'',''PARTNER'',''OPERATIONS_PARTNER'',''RESOURCE_PARTNER'',''DEPT_MANAGER'',''TEAM_LEAD'',''EMPLOYEE'') NOT NULL', 'SELECT 1');
PREPARE pandora_shareholder_role_stmt FROM @pandora_shareholder_role_ddl;
EXECUTE pandora_shareholder_role_stmt;
DEALLOCATE PREPARE pandora_shareholder_role_stmt;

SET @pandora_avatar_storage_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'users' AND column_name = 'avatar_storage_key') = 0,
  'ALTER TABLE users ADD COLUMN avatar_storage_key VARCHAR(255) NULL, ADD COLUMN avatar_mime VARCHAR(64) NULL, ADD COLUMN avatar_sha256 VARCHAR(64) NULL', 'SELECT 1');
PREPARE pandora_avatar_storage_stmt FROM @pandora_avatar_storage_ddl;
EXECUTE pandora_avatar_storage_stmt;
DEALLOCATE PREPARE pandora_avatar_storage_stmt;

SET @pandora_crm_tier_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_customers') > 0
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'crm_customers' AND column_name = 'tier') = 0,
  'ALTER TABLE crm_customers ADD COLUMN tier VARCHAR(20) NOT NULL DEFAULT ''NORMAL''', 'SELECT 1');
PREPARE pandora_crm_tier_stmt FROM @pandora_crm_tier_ddl;
EXECUTE pandora_crm_tier_stmt;
DEALLOCATE PREPARE pandora_crm_tier_stmt;

SET @pandora_crm_usage_biz_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_usage') > 0
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'crm_usage' AND column_name = 'business_id') = 0,
  'ALTER TABLE crm_usage ADD COLUMN business_id VARCHAR(36) NULL, ADD COLUMN service_status VARCHAR(20) NOT NULL DEFAULT ''COMPLETED'', ADD COLUMN actor_id VARCHAR(30) NULL, ADD COLUMN voided BOOLEAN NOT NULL DEFAULT FALSE, ADD COLUMN void_reason VARCHAR(200) NULL', 'SELECT 1');
PREPARE pandora_crm_usage_biz_stmt FROM @pandora_crm_usage_biz_ddl;
EXECUTE pandora_crm_usage_biz_stmt;
DEALLOCATE PREPARE pandora_crm_usage_biz_stmt;

SET @pandora_crm_staff_hired_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_staff') > 0
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'crm_staff' AND column_name = 'hired_on') = 0,
  'ALTER TABLE crm_staff ADD COLUMN hired_on DATE NULL', 'SELECT 1');
PREPARE pandora_crm_staff_hired_stmt FROM @pandora_crm_staff_hired_ddl;
EXECUTE pandora_crm_staff_hired_stmt;
DEALLOCATE PREPARE pandora_crm_staff_hired_stmt;

SET @pandora_crm_contract_renew_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_contracts') > 0
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'crm_contracts' AND column_name = 'renewed_from_id') = 0,
  'ALTER TABLE crm_contracts ADD COLUMN renewed_from_id VARCHAR(36) NULL', 'SELECT 1');
PREPARE pandora_crm_contract_renew_stmt FROM @pandora_crm_contract_renew_ddl;
EXECUTE pandora_crm_contract_renew_stmt;
DEALLOCATE PREPARE pandora_crm_contract_renew_stmt;

CREATE TABLE IF NOT EXISTS tasks (
  id VARCHAR(60) PRIMARY KEY,
  title VARCHAR(80) NOT NULL,
  detail TEXT,
  priority ENUM('HIGH','MEDIUM','LOW') NOT NULL,
  start_at DATETIME,
  due_at DATETIME NOT NULL,
  status ENUM('TODO','DOING','DONE') NOT NULL DEFAULT 'TODO',
  creator_id VARCHAR(30) NOT NULL,
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  completed_at DATETIME,
  revision INT NOT NULL DEFAULT 1,
  deleted BOOLEAN NOT NULL DEFAULT FALSE,
  INDEX idx_tasks_calendar (deleted, due_at, start_at),
  FOREIGN KEY (creator_id) REFERENCES users(id)
);

CREATE TABLE IF NOT EXISTS task_owners (
  task_id VARCHAR(60) NOT NULL,
  user_id VARCHAR(30) NOT NULL,
  PRIMARY KEY (task_id, user_id),
  INDEX idx_task_owners_user_task (user_id, task_id),
  FOREIGN KEY (task_id) REFERENCES tasks(id) ON DELETE CASCADE,
  FOREIGN KEY (user_id) REFERENCES users(id)
);

CREATE TABLE IF NOT EXISTS task_history (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  task_id VARCHAR(60) NOT NULL,
  at DATETIME NOT NULL,
  actor_id VARCHAR(30) NOT NULL,
  text VARCHAR(1200) NOT NULL,
  FOREIGN KEY (task_id) REFERENCES tasks(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS change_requests (
  id VARCHAR(60) PRIMARY KEY,
  kind ENUM('CREATE','EDIT','DELETE') NOT NULL,
  task_id VARCHAR(60) NOT NULL,
  proposer_id VARCHAR(30) NOT NULL,
  status ENUM('PENDING','APPROVED','REJECTED','WITHDRAWN') NOT NULL DEFAULT 'PENDING',
  after_json LONGTEXT,
  before_json LONGTEXT,
  expected_revision INT,
  propose_reason VARCHAR(500),
  reason VARCHAR(500),
  reviewer_id VARCHAR(30),
  reviewers_json LONGTEXT,
  reviews_json LONGTEXT,
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  reviewed_at DATETIME,
  FOREIGN KEY (proposer_id) REFERENCES users(id),
  FOREIGN KEY (reviewer_id) REFERENCES users(id)
);

CREATE TABLE IF NOT EXISTS work_logs (
  id VARCHAR(60) PRIMARY KEY,
  author_id VARCHAR(30) NOT NULL,
  date DATE NOT NULL,
  title VARCHAR(80) NOT NULL,
  content TEXT NOT NULL,
  task_id VARCHAR(60),
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_log_author_date (author_id, date),
  FOREIGN KEY (author_id) REFERENCES users(id)
);

CREATE TABLE IF NOT EXISTS log_versions (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  log_id VARCHAR(60) NOT NULL,
  title VARCHAR(80) NOT NULL,
  content TEXT NOT NULL,
  task_id VARCHAR(60),
  tag_id VARCHAR(40),
  at DATETIME NOT NULL,
  actor_id VARCHAR(30) NOT NULL,
  FOREIGN KEY (log_id) REFERENCES work_logs(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS announcements (
  id VARCHAR(60) PRIMARY KEY,
  title VARCHAR(120) NOT NULL,
  content TEXT NOT NULL,
  category VARCHAR(40) NOT NULL,
  date DATE NOT NULL,
  pinned BOOLEAN NOT NULL DEFAULT FALSE
);

CREATE TABLE IF NOT EXISTS pins (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  user_id VARCHAR(30) NOT NULL,
  task_id VARCHAR(60) NOT NULL,
  UNIQUE KEY uk_pin_user_task (user_id, task_id),
  FOREIGN KEY (user_id) REFERENCES users(id),
  FOREIGN KEY (task_id) REFERENCES tasks(id)
);

CREATE TABLE IF NOT EXISTS highlights (
  id VARCHAR(60) PRIMARY KEY,
  kind VARCHAR(16) NOT NULL,
  audience VARCHAR(30) NOT NULL DEFAULT '',
  position INT NOT NULL,
  title VARCHAR(120) NOT NULL,
  content TEXT NOT NULL,
  task_id VARCHAR(60),
  enabled BOOLEAN NOT NULL DEFAULT TRUE,
  UNIQUE KEY uk_highlight_slot (kind, audience, position)
);

-- Upgrade existing installations without dropping business data.

SET @pandora_ddl = IF(
  (SELECT LOCATE('WITHDRAWN', UPPER(column_type)) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'change_requests' AND column_name = 'status') = 0,
  'ALTER TABLE change_requests MODIFY COLUMN status ENUM(''PENDING'',''APPROVED'',''REJECTED'',''WITHDRAWN'') NOT NULL DEFAULT ''PENDING''', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'change_requests' AND column_name = 'reviewers_json') = 0,
  'ALTER TABLE change_requests ADD COLUMN reviewers_json LONGTEXT', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'change_requests' AND column_name = 'reviews_json') = 0,
  'ALTER TABLE change_requests ADD COLUMN reviews_json LONGTEXT', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'users' AND column_name = 'phone') = 0,
  'ALTER TABLE users ADD COLUMN phone VARCHAR(20)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'users' AND column_name = 'gender') = 0,
  'ALTER TABLE users ADD COLUMN gender VARCHAR(8)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'users' AND column_name = 'id_number') = 0,
  'ALTER TABLE users ADD COLUMN id_number VARCHAR(18)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'users' AND column_name = 'avatar_data') = 0,
  'ALTER TABLE users ADD COLUMN avatar_data LONGTEXT', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'users' AND index_name = 'uk_users_phone') = 0,
  'CREATE UNIQUE INDEX uk_users_phone ON users(phone)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'users' AND index_name = 'uk_users_id_number') = 0,
  'CREATE UNIQUE INDEX uk_users_id_number ON users(id_number)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'users' AND column_name = 'enabled') = 0,
  'ALTER TABLE users ADD COLUMN enabled BOOLEAN NOT NULL DEFAULT TRUE', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'users' AND column_name = 'auth_version') = 0,
  'ALTER TABLE users ADD COLUMN auth_version BIGINT NOT NULL DEFAULT 0', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'announcements' AND column_name = 'pinned') = 0,
  'ALTER TABLE announcements ADD COLUMN pinned BOOLEAN NOT NULL DEFAULT FALSE', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;


-- Explicit task intervals; existing tasks keep their original single due-date display.
SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'tasks' AND column_name = 'start_at') = 0,
  'ALTER TABLE tasks ADD COLUMN start_at DATETIME', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

-- 日历按负责人和日期范围查询，避免扫描全部任务及重复读取负责人关系。
SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'tasks' AND index_name = 'idx_tasks_calendar') = 0,
  'ALTER TABLE tasks ADD INDEX idx_tasks_calendar (deleted, due_at, start_at)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'task_owners' AND index_name = 'idx_task_owners_user_task') = 0,
  'ALTER TABLE task_owners ADD INDEX idx_task_owners_user_task (user_id, task_id)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

-- Tags table
CREATE TABLE IF NOT EXISTS tags (
  id VARCHAR(40) PRIMARY KEY,
  name VARCHAR(40) NOT NULL,
  color VARCHAR(20) NOT NULL,
  description VARCHAR(200),
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP
);

-- Add tag_id to tasks
SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'tasks' AND column_name = 'tag_id') = 0,
  'ALTER TABLE tasks ADD COLUMN tag_id VARCHAR(40)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

-- Add tag_id to work_logs
SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'work_logs' AND column_name = 'tag_id') = 0,
  'ALTER TABLE work_logs ADD COLUMN tag_id VARCHAR(40)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

-- Log comments table
CREATE TABLE IF NOT EXISTS log_comments (
  id VARCHAR(60) PRIMARY KEY,
  log_id VARCHAR(60) NOT NULL,
  author_id VARCHAR(40) NOT NULL,
  content VARCHAR(1000) NOT NULL,
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  INDEX idx_log_comments_log (log_id)
);

-- Daily personal todos
CREATE TABLE IF NOT EXISTS daily_todos (
  id VARCHAR(40) PRIMARY KEY,
  owner_id VARCHAR(30) NOT NULL,
  date DATE NOT NULL,
  title VARCHAR(120) NOT NULL,
  done BOOLEAN NOT NULL DEFAULT FALSE,
  created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
  INDEX idx_daily_todos_owner_date (owner_id, date)
);

-- 操作流水：系统日志页按时间线展示员工的所有操作
SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'daily_todos' AND column_name = 'color') = 0,
  'ALTER TABLE daily_todos ADD COLUMN color VARCHAR(7) DEFAULT ''#567c73''', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

-- Remember initialized demo checklists independently of user-editable todo rows.
CREATE TABLE IF NOT EXISTS demo_activity_days (
  id VARCHAR(50) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS operation_logs (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  at DATETIME NOT NULL,
  actor_id VARCHAR(30) NOT NULL,
  actor_name VARCHAR(30) NOT NULL,
  action VARCHAR(40) NOT NULL,
  target VARCHAR(160) NOT NULL DEFAULT '',
  summary VARCHAR(600) NOT NULL DEFAULT '',
  INDEX idx_operation_at (at),
  INDEX idx_operation_actor (actor_id)
);

-- 每日事项属于个人隐私，历史操作流水不再保留事项标题。
UPDATE operation_logs SET target = '每日事项'
WHERE action IN ('新增每日事项','完成每日事项','恢复每日事项','移动每日事项','撤销事项改期','修改事项颜色')
  AND target <> '每日事项';

-- 首页内容更新消息，按接收成员和时间查询。
CREATE TABLE IF NOT EXISTS workspace_notifications (
  id VARCHAR(60) PRIMARY KEY,
  recipient_id VARCHAR(30) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  target_id VARCHAR(60) NOT NULL,
  title VARCHAR(120) NOT NULL,
  summary VARCHAR(160) NOT NULL,
  created_at DATETIME(6) NOT NULL,
  read_at DATETIME(6) NULL,
  INDEX idx_notification_recipient (recipient_id, created_at)
);

-- One-time undo restores only the date recorded by the last successful move.
SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'daily_todos' AND column_name = 'previous_date') = 0,
  'ALTER TABLE daily_todos ADD COLUMN previous_date DATE, ADD COLUMN move_token VARCHAR(36), ADD COLUMN revision BIGINT NOT NULL DEFAULT 0', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

-- Mark known untouched seed records once; user edits become real submissions.
SET @pandora_mark_demo = (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'work_logs' AND column_name = 'is_demo') = 0;
SET @pandora_ddl = IF(@pandora_mark_demo,
  'ALTER TABLE work_logs ADD COLUMN is_demo BOOLEAN NOT NULL DEFAULT FALSE', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;
SET @pandora_ddl = IF(@pandora_mark_demo,
  'UPDATE work_logs l SET is_demo = TRUE WHERE (l.id LIKE ''demo-log-%'' OR l.id REGEXP ''^l[0-9]+$'') AND NOT EXISTS (SELECT 1 FROM log_versions v WHERE v.log_id = l.id)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

-- 标签按紧急程度着色：URGENT / IMPORTANT / NORMAL / LONGTERM
SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'tags' AND column_name = 'urgency') = 0,
  'ALTER TABLE tags ADD COLUMN urgency VARCHAR(16) NOT NULL DEFAULT ''NORMAL''', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

-- 平滑升级：日志版本补充 tag_id，评论表对齐 work_logs.id 宽度，幂等表补充创建时间
SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'log_versions' AND column_name = 'tag_id') = 0,
  'ALTER TABLE log_versions ADD COLUMN tag_id VARCHAR(40)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COALESCE(character_maximum_length, 0) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'log_comments' AND column_name = 'log_id') < 60,
  'ALTER TABLE log_comments MODIFY COLUMN id VARCHAR(60) NOT NULL, MODIFY COLUMN log_id VARCHAR(60) NOT NULL', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'write_receipts' AND column_name = 'created_at') = 0,
  'ALTER TABLE write_receipts ADD COLUMN created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'write_receipts' AND index_name = 'idx_write_receipts_created_at') = 0,
  'ALTER TABLE write_receipts ADD INDEX idx_write_receipts_created_at (created_at)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'workspace_notifications' AND column_name = 'kind' AND COALESCE(character_maximum_length, 0) < 32) > 0,
  'ALTER TABLE workspace_notifications MODIFY COLUMN kind VARCHAR(32) NOT NULL', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'change_requests' AND column_name = 'propose_reason') = 0,
  'ALTER TABLE change_requests ADD COLUMN propose_reason VARCHAR(500)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

-- 平滑升级：CRM 客户规范化手机号、会员扩展统计、商城订单扩展索引
SET @pandora_crm_phone_norm = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_customers') > 0
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'crm_customers' AND column_name = 'phone_normalized') = 0,
  'ALTER TABLE crm_customers ADD COLUMN phone_normalized VARCHAR(40) NULL, ADD INDEX idx_crm_customers_phone_norm (phone_normalized), ADD INDEX idx_crm_customers_name (name)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_crm_phone_norm;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_crm_phone_backfill = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_customers') > 0
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'crm_customers' AND column_name = 'phone_normalized') > 0,
  'UPDATE crm_customers SET phone_normalized = TRIM(LEADING ''+86'' FROM REPLACE(REPLACE(REPLACE(REPLACE(TRIM(COALESCE(phone, '''')), '' '', ''''), ''-'', ''''), ''('', ''''), '')'', '''')) WHERE phone IS NOT NULL AND phone <> '''' AND (phone_normalized IS NULL OR phone_normalized = '''')', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_crm_phone_backfill;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_crm_member_ext = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_memberships') > 0
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'crm_memberships' AND column_name = 'saved_amount') = 0,
  'ALTER TABLE crm_memberships MODIFY COLUMN starts_on DATE NULL, MODIFY COLUMN ends_on DATE NULL, ADD COLUMN notes VARCHAR(500) NULL, ADD COLUMN saved_amount DECIMAL(14,2) NOT NULL DEFAULT 0.00, ADD COLUMN activity_count INT NOT NULL DEFAULT 0, ADD COLUMN missed_prize_count INT NOT NULL DEFAULT 0', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_crm_member_ext;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_crm_mem_idx = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_memberships') > 0
  AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'crm_memberships' AND index_name = 'idx_crm_memberships_cust_active_end') = 0,
  'ALTER TABLE crm_memberships ADD INDEX idx_crm_memberships_cust_active_end (customer_id, active, ends_on)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_crm_mem_idx;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_crm_biz_idx1 = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_business') > 0
  AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'crm_business' AND index_name = 'idx_crm_business_cust_date') = 0,
  'ALTER TABLE crm_business ADD INDEX idx_crm_business_cust_date (customer_id, business_date), ADD INDEX idx_crm_business_kind_status_date (kind, status, business_date), ADD INDEX idx_crm_business_owner_date (owner_id, business_date)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_crm_biz_idx1;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_crm_rev_idx = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_revenue') > 0
  AND (SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = 'crm_revenue' AND index_name = 'idx_crm_revenue_biz_status') = 0,
  'ALTER TABLE crm_revenue ADD INDEX idx_crm_revenue_biz_status (business_id, status), ADD INDEX idx_crm_revenue_entry_status (entry_date, status)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_crm_rev_idx;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

-- 平滑升级：通知已读时间戳、合同存储解耦元数据列
SET @pandora_notice_read_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'workspace_notifications' AND column_name = 'read_at') = 0,
  'ALTER TABLE workspace_notifications ADD COLUMN read_at DATETIME(6) NULL', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_notice_read_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_contract_storage_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_contracts') > 0
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'crm_contracts' AND column_name = 'storage_key') = 0,
  'ALTER TABLE crm_contracts ADD COLUMN storage_key VARCHAR(255) NULL, ADD COLUMN file_size BIGINT NULL, ADD COLUMN file_sha256 VARCHAR(64) NULL', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_contract_storage_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_contract_att_storage_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_contract_attachments') > 0
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'crm_contract_attachments' AND column_name = 'storage_key') = 0,
  'ALTER TABLE crm_contract_attachments MODIFY COLUMN file_data LONGBLOB NULL, ADD COLUMN storage_key VARCHAR(255) NULL, ADD COLUMN file_size BIGINT NULL, ADD COLUMN file_sha256 VARCHAR(64) NULL', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_contract_att_storage_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

-- 平滑升级：客户负责部门、无固定期限合同、服务事项去“业务”化字段与独立营收来源
SET @pandora_cust_dept_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_customers') > 0
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'crm_customers' AND column_name = 'department') = 0,
  'ALTER TABLE crm_customers ADD COLUMN department VARCHAR(60) NOT NULL DEFAULT '''', ADD INDEX idx_crm_customers_dept (department)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_cust_dept_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_contract_type_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_contracts') > 0
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'crm_contracts' AND column_name = 'contract_type') = 0,
  'ALTER TABLE crm_contracts ADD COLUMN contract_type VARCHAR(20) NOT NULL DEFAULT ''LABOR'', ADD COLUMN indefinite BOOLEAN NOT NULL DEFAULT FALSE, MODIFY COLUMN ends_on DATE NULL', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_contract_type_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_biz_dept_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_business') > 0
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'crm_business' AND column_name = 'recorded_by') = 0,
  'ALTER TABLE crm_business MODIFY COLUMN customer_id VARCHAR(36) NULL, ADD COLUMN department VARCHAR(60) NOT NULL DEFAULT '''', ADD COLUMN recorded_by VARCHAR(30) NULL, ADD INDEX idx_crm_business_dept_date (department, business_date)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_biz_dept_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_rev_source_ddl = IF(
  (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'crm_revenue') > 0
  AND (SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'crm_revenue' AND column_name = 'source_type') = 0,
  'ALTER TABLE crm_revenue MODIFY COLUMN business_id VARCHAR(36) NULL, ADD COLUMN source_type VARCHAR(20) NOT NULL DEFAULT ''SERVICE_ITEM'', ADD COLUMN customer_id VARCHAR(36) NULL, ADD COLUMN description VARCHAR(200) NULL, ADD INDEX idx_crm_revenue_source_date (source_type, entry_date)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_rev_source_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

SET @pandora_refund_ddl = IF(
  EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='crm_revenue')
  AND NOT EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='crm_revenue' AND column_name='original_revenue_id'),
  'ALTER TABLE crm_revenue ADD COLUMN original_revenue_id VARCHAR(36), ADD COLUMN confirmed_refund DECIMAL(14,2), ADD COLUMN refund_reason VARCHAR(200), ADD INDEX idx_crm_original_revenue (original_revenue_id)', 'SELECT 1');
PREPARE pandora_migration FROM @pandora_refund_ddl;
EXECUTE pandora_migration;
DEALLOCATE PREPARE pandora_migration;

-- Capture the previous schema before crm-schema.sql creates the grant tables.
CREATE TABLE IF NOT EXISTS crm_migration_state (
  migration_key VARCHAR(64) PRIMARY KEY,
  pending BOOLEAN NOT NULL
);
INSERT IGNORE INTO crm_migration_state (migration_key, pending)
SELECT 'dynamic-grants-v1',
  EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('crm_roles','crm_customer_owners'))
  AND NOT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name IN ('crm_permission_grants','crm_customer_grants'));
