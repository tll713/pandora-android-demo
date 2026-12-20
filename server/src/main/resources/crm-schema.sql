CREATE TABLE IF NOT EXISTS crm_migration_state (
  migration_key VARCHAR(64) PRIMARY KEY,
  pending BOOLEAN NOT NULL
);

CREATE TABLE IF NOT EXISTS crm_customers (
  id VARCHAR(36) PRIMARY KEY,
  name VARCHAR(100) NOT NULL,
  type VARCHAR(20) NOT NULL,
  tier VARCHAR(20) NOT NULL DEFAULT 'NORMAL',
  department VARCHAR(60) NOT NULL DEFAULT '',
  phone VARCHAR(40),
  phone_normalized VARCHAR(40),
  company VARCHAR(150),
  notes VARCHAR(1000),
  INDEX idx_crm_customers_phone_norm (phone_normalized),
  INDEX idx_crm_customers_name (name),
  INDEX idx_crm_customers_dept (department)
);

CREATE TABLE IF NOT EXISTS crm_customer_owners (
  customer_id VARCHAR(36) PRIMARY KEY,
  user_id VARCHAR(30) NOT NULL,
  FOREIGN KEY (customer_id) REFERENCES crm_customers(id),
  FOREIGN KEY (user_id) REFERENCES users(id),
  INDEX (user_id)
);

CREATE TABLE IF NOT EXISTS crm_customer_grants (
  customer_id VARCHAR(36) NOT NULL,
  user_id VARCHAR(30) NOT NULL,
  granted_by VARCHAR(30),
  grant_source VARCHAR(20) NOT NULL DEFAULT 'GLOBAL',
  granted_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (customer_id, user_id),
  INDEX idx_crm_cg_user (user_id),
  INDEX idx_crm_cg_granter (granted_by),
  FOREIGN KEY (customer_id) REFERENCES crm_customers(id),
  FOREIGN KEY (user_id) REFERENCES users(id)
);

CREATE TABLE IF NOT EXISTS crm_roles (
  user_id VARCHAR(30) NOT NULL,
  role VARCHAR(20) NOT NULL,
  PRIMARY KEY (user_id, role),
  FOREIGN KEY (user_id) REFERENCES users(id)
);

CREATE TABLE IF NOT EXISTS crm_permission_grants (
  user_id VARCHAR(30) NOT NULL,
  permission VARCHAR(40) NOT NULL,
  data_scope VARCHAR(20) NOT NULL DEFAULT 'ASSIGNED',
  granted_by VARCHAR(30),
  grant_source VARCHAR(20) NOT NULL DEFAULT 'GLOBAL',
  granted_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (user_id, permission),
  INDEX idx_crm_perm_granter (granted_by),
  FOREIGN KEY (user_id) REFERENCES users(id)
);

CREATE TABLE IF NOT EXISTS crm_memberships (
  id VARCHAR(36) PRIMARY KEY,
  customer_id VARCHAR(36) NOT NULL,
  kind VARCHAR(20) NOT NULL,
  tier VARCHAR(100) NOT NULL,
  starts_on DATE NULL,
  ends_on DATE NULL,
  active BOOLEAN NOT NULL,
  notes VARCHAR(500),
  saved_amount DECIMAL(14,2) NOT NULL DEFAULT 0.00,
  activity_count INT NOT NULL DEFAULT 0,
  missed_prize_count INT NOT NULL DEFAULT 0,
  FOREIGN KEY (customer_id) REFERENCES crm_customers(id),
  INDEX idx_crm_memberships_cust_active_end (customer_id, active, ends_on)
);

CREATE TABLE IF NOT EXISTS crm_entitlements (
  id VARCHAR(36) PRIMARY KEY,
  membership_id VARCHAR(36) NOT NULL,
  name VARCHAR(100) NOT NULL,
  quantity INT NOT NULL,
  FOREIGN KEY (membership_id) REFERENCES crm_memberships(id)
);

CREATE TABLE IF NOT EXISTS crm_usage (
  id VARCHAR(36) PRIMARY KEY,
  entitlement_id VARCHAR(36) NOT NULL,
  used_on DATE NOT NULL,
  quantity INT NOT NULL,
  notes VARCHAR(500) NOT NULL,
  business_id VARCHAR(36),
  service_status VARCHAR(20) NOT NULL DEFAULT 'COMPLETED',
  actor_id VARCHAR(30),
  voided BOOLEAN NOT NULL DEFAULT FALSE,
  void_reason VARCHAR(200),
  FOREIGN KEY (entitlement_id) REFERENCES crm_entitlements(id)
);

CREATE TABLE IF NOT EXISTS crm_business (
  id VARCHAR(36) PRIMARY KEY,
  customer_id VARCHAR(36) NULL,
  kind VARCHAR(20) NOT NULL,
  title VARCHAR(150) NOT NULL,
  business_date DATE NOT NULL,
  status VARCHAR(20) NOT NULL,
  owner_id VARCHAR(30),
  department VARCHAR(60) NOT NULL DEFAULT '',
  recorded_by VARCHAR(30),
  notes VARCHAR(1000) NOT NULL,
  FOREIGN KEY (customer_id) REFERENCES crm_customers(id),
  FOREIGN KEY (owner_id) REFERENCES users(id),
  INDEX (business_date),
  INDEX idx_crm_business_cust_date (customer_id, business_date),
  INDEX idx_crm_business_kind_status_date (kind, status, business_date),
  INDEX idx_crm_business_owner_date (owner_id, business_date),
  INDEX idx_crm_business_dept_date (department, business_date)
);

CREATE TABLE IF NOT EXISTS crm_participants (
  business_id VARCHAR(36) NOT NULL,
  user_id VARCHAR(30) NOT NULL,
  PRIMARY KEY (business_id, user_id),
  FOREIGN KEY (business_id) REFERENCES crm_business(id),
  FOREIGN KEY (user_id) REFERENCES users(id),
  INDEX (user_id)
);

CREATE TABLE IF NOT EXISTS crm_revenue (
  id VARCHAR(36) PRIMARY KEY,
  business_id VARCHAR(36) NULL,
  source_type VARCHAR(20) NOT NULL DEFAULT 'SERVICE_ITEM',
  customer_id VARCHAR(36) NULL,
  description VARCHAR(200) NULL,
  entry_date DATE NOT NULL,
  amount DECIMAL(14,2) NOT NULL,
  status VARCHAR(20) NOT NULL,
  reference_no VARCHAR(100) NOT NULL,
  original_revenue_id VARCHAR(36),
  confirmed_refund DECIMAL(14,2),
  refund_reason VARCHAR(200),
  INDEX idx_crm_original_revenue (original_revenue_id),
  FOREIGN KEY (business_id) REFERENCES crm_business(id),
  INDEX (entry_date),
  INDEX idx_crm_revenue_biz_status (business_id, status),
  INDEX idx_crm_revenue_entry_status (entry_date, status),
  INDEX idx_crm_revenue_source_date (source_type, entry_date)
);

CREATE TABLE IF NOT EXISTS crm_staff (
  user_id VARCHAR(30) PRIMARY KEY,
  position_name VARCHAR(100) NOT NULL,
  duties VARCHAR(1000) NOT NULL,
  hired_on DATE,
  FOREIGN KEY (user_id) REFERENCES users(id)
);

CREATE TABLE IF NOT EXISTS crm_contracts (
  id VARCHAR(36) PRIMARY KEY,
  user_id VARCHAR(30) NOT NULL,
  contract_type VARCHAR(20) NOT NULL DEFAULT 'LABOR',
  title VARCHAR(150) NOT NULL,
  starts_on DATE NOT NULL,
  ends_on DATE NULL,
  indefinite BOOLEAN NOT NULL DEFAULT FALSE,
  active BOOLEAN NOT NULL,
  file_name VARCHAR(200),
  file_data LONGBLOB,
  storage_key VARCHAR(255),
  file_size BIGINT,
  file_sha256 VARCHAR(64),
  renewed_from_id VARCHAR(36),
  FOREIGN KEY (user_id) REFERENCES users(id),
  INDEX (active, ends_on)
);

CREATE TABLE IF NOT EXISTS crm_contract_attachments (
  id VARCHAR(36) PRIMARY KEY,
  contract_id VARCHAR(36) NOT NULL,
  file_name VARCHAR(200) NOT NULL,
  file_data LONGBLOB,
  storage_key VARCHAR(255),
  file_size BIGINT,
  file_sha256 VARCHAR(64),
  uploaded_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (contract_id) REFERENCES crm_contracts(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS crm_contract_reminders (
  contract_id VARCHAR(36) NOT NULL,
  ends_on DATE NOT NULL,
  PRIMARY KEY (contract_id, ends_on),
  FOREIGN KEY (contract_id) REFERENCES crm_contracts(id)
);

CREATE TABLE IF NOT EXISTS crm_membership_reminders (
  membership_id VARCHAR(36) NOT NULL,
  ends_on DATE NOT NULL,
  PRIMARY KEY (membership_id, ends_on),
  FOREIGN KEY (membership_id) REFERENCES crm_memberships(id)
);

CREATE TABLE IF NOT EXISTS crm_store_import_sources (
    source_name VARCHAR(40) PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS crm_store_members (
  source_name VARCHAR(40) NOT NULL,
  external_id VARCHAR(100) NOT NULL,
  membership_id VARCHAR(36) NOT NULL UNIQUE,
  PRIMARY KEY (source_name, external_id),
  FOREIGN KEY (membership_id) REFERENCES crm_memberships(id)
);

CREATE TABLE IF NOT EXISTS crm_store_orders (
  source_name VARCHAR(40) NOT NULL,
  external_id VARCHAR(100) NOT NULL,
  business_id VARCHAR(36) NOT NULL UNIQUE,
  revenue_id VARCHAR(36) NOT NULL UNIQUE,
  PRIMARY KEY (source_name, external_id),
  FOREIGN KEY (business_id) REFERENCES crm_business(id),
  FOREIGN KEY (revenue_id) REFERENCES crm_revenue(id)
);

CREATE TABLE IF NOT EXISTS crm_store_order_details (
  business_id VARCHAR(36) PRIMARY KEY,
  order_no VARCHAR(100) NOT NULL,
  trade_no VARCHAR(100),
  consignee VARCHAR(100),
  phone VARCHAR(40),
  shipping_address VARCHAR(500),
  express_company VARCHAR(80),
  tracking_no VARCHAR(100),
  product_info TEXT,
  order_amount DECIMAL(14,2) NOT NULL DEFAULT 0.00,
  paid_amount DECIMAL(14,2) NOT NULL DEFAULT 0.00,
  order_status_raw VARCHAR(40),
  payment_status_raw VARCHAR(40),
  ordered_at DATETIME,
  FOREIGN KEY (business_id) REFERENCES crm_business(id) ON DELETE CASCADE,
  INDEX idx_store_order_no (order_no),
  INDEX idx_store_trade_no (trade_no),
  INDEX idx_store_ordered_at (ordered_at)
);

CREATE TABLE IF NOT EXISTS crm_store_sync_cursor (
  source_name VARCHAR(40) PRIMARY KEY,
  cursor_updated_at VARCHAR(40),
  cursor_external_id VARCHAR(100) NOT NULL DEFAULT '',
  saved_at VARCHAR(40) NOT NULL
);

CREATE TABLE IF NOT EXISTS crm_store_sync_batches (
  id VARCHAR(36) PRIMARY KEY,
  source_name VARCHAR(40) NOT NULL,
  status VARCHAR(20) NOT NULL,
  trigger_name VARCHAR(20) NOT NULL,
  staged BOOLEAN NOT NULL DEFAULT FALSE,
  pages INT NOT NULL DEFAULT 0,
  item_count INT NOT NULL DEFAULT 0,
  applied_count INT NOT NULL DEFAULT 0,
  skipped_count INT NOT NULL DEFAULT 0,
  start_updated_at VARCHAR(40),
  start_external_id VARCHAR(100) NOT NULL DEFAULT '',
  target_updated_at VARCHAR(40),
  target_external_id VARCHAR(100) NOT NULL DEFAULT '',
  error VARCHAR(1000),
  started_at VARCHAR(40) NOT NULL,
  finished_at VARCHAR(40),
  INDEX (source_name, started_at)
);

CREATE TABLE IF NOT EXISTS crm_store_sync_items (
  batch_id VARCHAR(36) NOT NULL,
  item_kind VARCHAR(20) NOT NULL,
  external_id VARCHAR(100) NOT NULL,
  external_updated_at VARCHAR(40) NOT NULL,
  external_version BIGINT NOT NULL,
  payload LONGTEXT NOT NULL,
  status VARCHAR(20) NOT NULL,
  error VARCHAR(1000),
  PRIMARY KEY (batch_id, item_kind, external_id),
  FOREIGN KEY (batch_id) REFERENCES crm_store_sync_batches(id),
  INDEX (batch_id, status)
);

CREATE TABLE IF NOT EXISTS crm_store_sync_state (
  source_name VARCHAR(40) NOT NULL,
  item_kind VARCHAR(20) NOT NULL,
  external_id CHAR(64) NOT NULL,
  external_updated_at VARCHAR(40) NOT NULL,
  external_version BIGINT NOT NULL,
  PRIMARY KEY (source_name, item_kind, external_id)
);

CREATE TABLE IF NOT EXISTS crm_item_successors (
  business_id VARCHAR(36) PRIMARY KEY,
  user_id VARCHAR(30) NOT NULL,
  FOREIGN KEY (business_id) REFERENCES crm_business(id) ON DELETE CASCADE,
  FOREIGN KEY (user_id) REFERENCES users(id),
  INDEX idx_item_successor_user (user_id)
);

CREATE TABLE IF NOT EXISTS private_event_notes (
  event_id VARCHAR(60) NOT NULL,
  user_id VARCHAR(30) NOT NULL,
  content VARCHAR(1000) NOT NULL,
  PRIMARY KEY(event_id,user_id),
  FOREIGN KEY (event_id) REFERENCES highlights(id) ON DELETE CASCADE,
  FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
);
