// Local-only rehearsal. Never point Spring or mysql at an existing application database.
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { existsSync, readFileSync, readdirSync } from 'node:fs';
import path from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';

const root = fileURLToPath(new URL('../', import.meta.url));
const jar = path.join(root, 'server/target/server-0.0.1-SNAPSHOT.jar');
assert.ok(existsSync(jar), 'Package the server JAR first');
const envPath = path.join(root, '.env');
// Match bench-mysql-crm's literal values, including embedded # characters.
const local = {};
if (existsSync(envPath)) {
  for (const line of readFileSync(envPath, 'utf8').split(/\r?\n/)) {
    const m = line.match(/^\s*(PANDORA_DB_USERNAME|PANDORA_DB_PASSWORD)=(.*)$/);
    if (m) local[m[1]] = m[2].trim();
  }
}
const username = process.env.PANDORA_DB_USERNAME || local.PANDORA_DB_USERNAME || 'root';
const password = process.env.PANDORA_DB_PASSWORD ?? local.PANDORA_DB_PASSWORD ?? '';
const db = 'pandora_ops_test_' + randomBytes(10).toString('hex');
const mysqlHome = path.join(process.env.ProgramFiles || 'C:/Program Files', 'MySQL');
const exe = (existsSync(mysqlHome) && readdirSync(mysqlHome)
  .map(dir => path.join(mysqlHome, dir, 'bin', 'mysql.exe')).find(f => existsSync(f))) || 'mysql';

function sql(statement, selectDb = true) {
  const args = ['--no-defaults', '--protocol=TCP', '-h127.0.0.1', '-P3306', '-u', username,
    '--default-character-set=utf8mb4', '--batch', '--skip-column-names'];
  if (selectDb) args.push(db);
  return execFileSync(exe, args, { input: statement, env: { ...process.env, MYSQL_PWD: password },
    windowsHide: true, encoding: 'utf8' }).trim();
}

const admin = { identifier: '13900000001', password: randomBytes(20).toString('hex') };
const founder = { identifier: '13900000002', password: randomBytes(20).toString('hex') };
const secret = randomBytes(64).toString('hex');
let server, base, token;

async function request(endpoint, method = 'GET', body) {
  const headers = { 'Content-Type': 'application/json' };
  if (token && endpoint !== '/auth/login') headers.Authorization = 'Bearer ' + token;
  const res = await fetch(base + endpoint, { method, headers, body: JSON.stringify(body), signal: AbortSignal.timeout(10000) });
  if (!res.ok) throw new Error(method + ' ' + endpoint + ' returned ' + res.status);
  const text = await res.text();
  return text ? JSON.parse(text) : null;
}

async function start() {
  let log = '';
  server = spawn('java', ['-Xms128m', '-Xmx768m', '-jar', jar,
    '--server.address=127.0.0.1', '--server.port=0', '--pandora.demo-data.enabled=false',
    '--pandora.security.require-https=false', '--pandora.calendar.sync-enabled=false',
    '--pandora.crm.reminders-cron=-', '--pandora.crm.store-sync.enabled=false',
    '--pandora.storage.provider=local', '--pandora.bootstrap.enabled=true',
    '--spring.datasource.url=jdbc:mysql://127.0.0.1:3306/' + db + '?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai&characterEncoding=UTF-8'
  ], { cwd: root, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'], env: {
    ...process.env, PANDORA_DB_USERNAME: username, PANDORA_DB_PASSWORD: password,
    PANDORA_BOOTSTRAP_ADMIN_PHONE: admin.identifier, PANDORA_BOOTSTRAP_ADMIN_PASSWORD: admin.password,
    PANDORA_BOOTSTRAP_FOUNDER_PHONE: founder.identifier, PANDORA_BOOTSTRAP_FOUNDER_PASSWORD: founder.password,
    PANDORA_JWT_SECRET: secret
  } });
  for (const stream of [server.stdout, server.stderr]) stream.on('data', data => { log = (log + data).slice(-30000); });
  await once(server, 'spawn');
  const deadline = Date.now() + 90000;
  while (server.exitCode === null && Date.now() < deadline) {
    await delay(300);
    const port = log.match(/Tomcat started on port (\d+)/)?.[1];
    if (!port || !/Started \w+Application in/.test(log)) continue;
    if (sql("SELECT COUNT(*) FROM users WHERE role IN ('ADMIN','FOUNDER')") !== '2') continue;
    if (sql("SELECT pending FROM crm_migration_state WHERE migration_key='dynamic-grants-v1'") !== '0') continue;
    base = 'http://127.0.0.1:' + port + '/api';
    token = (await request('/auth/login', 'POST', admin)).token;
    assert.ok(token && (await request('/auth/login', 'POST', founder)).token);
    assert.equal(sql("SELECT GROUP_CONCAT(role ORDER BY phone) FROM users WHERE role IN ('ADMIN','FOUNDER')"), 'ADMIN,FOUNDER');
    return;
  }
  throw new Error('Server startup failed. ' + log.split('\n').filter(l => l.includes('Caused by:')).slice(-3).join('\n'));
}

async function stop() {
  if (server?.pid && server.exitCode === null && server.signalCode === null) {
    const exited = once(server, 'exit');
    server.kill();
    await exited;
  }
}

const report = '/crm/revenue?from=2026-11-30&to=2026-11-30';
const owner = "SELECT user_id FROM crm_customer_grants WHERE customer_id='legacy-c'";
const grants = "SELECT COUNT(*) FROM crm_permission_grants WHERE user_id='legacy-a'";
sql('CREATE DATABASE ' + db + ' CHARACTER SET utf8mb4', false);
try {
  console.log('Local MySQL', sql('SELECT VERSION()'), db);
  await start();
  assert.equal(sql('SELECT COUNT(*) FROM users'), '2');
  const originalUsers = sql('SELECT id, role FROM users ORDER BY id');
  await stop();
  console.log('PASS empty database, demo disabled, separate ADMIN and FOUNDER logins');

  // Reconstruct the relevant pre-upgrade tables inside this run's disposable database.
  sql(`
    DROP TABLE crm_permission_grants, crm_customer_grants, crm_migration_state;
    ALTER TABLE crm_revenue DROP INDEX idx_crm_original_revenue,
      DROP COLUMN original_revenue_id, DROP COLUMN confirmed_refund, DROP COLUMN refund_reason;
    INSERT INTO users(id,name,department,role,password_hash) VALUES
      ('legacy-a','A','sales','EMPLOYEE','disabled'), ('legacy-b','B','sales','EMPLOYEE','disabled');
    INSERT INTO crm_roles(user_id,role) VALUES ('legacy-a','OPERATIONS');
    INSERT INTO crm_customers(id,name,type) VALUES ('legacy-c','customer','PERSON');
    INSERT INTO crm_customer_owners(customer_id,user_id) VALUES ('legacy-c','legacy-a');
    INSERT INTO crm_business(id,customer_id,kind,title,business_date,status,notes)
      VALUES ('legacy-order','legacy-c','MALL_ORDER','order','2026-11-30','COMPLETED','');
    INSERT INTO crm_revenue(id,business_id,entry_date,amount,status,reference_no)
      VALUES ('legacy-r','legacy-order','2026-11-30',1000,'REFUNDED','R1');
    INSERT INTO crm_store_orders VALUES ('mall','R1','legacy-order','legacy-r');
    INSERT INTO crm_store_order_details(business_id,order_no,paid_amount,payment_status_raw)
      VALUES ('legacy-order','R1',1000,'部分退款');
  `);
  await start();
  assert.equal(sql(grants), '3');
  assert.equal(sql(owner), 'legacy-a');
  const before = await request(report);
  assert.equal(before.entries[0].status, 'REVIEW');
  assert.equal(before.totals[0].reviewCount, 1);
  assert.equal(before.totals[0].net, 0);
  await request('/crm/revenue/legacy-r/confirm-refund', 'POST', { amount: 200, reason: 'R1' });
  const receipt = await request('/crm/revenue', 'POST', {
    status: 'RECEIVED', description: 'manual receipt', amount: 100, entryDate: '2026-09-30'
  });
  assert.ok(receipt.id);
  const refund = () => request('/crm/revenue', 'POST', { status: 'REFUNDED', originalRevenueId: receipt.id,
    amount: 70, refundReason: 'rescheduled', entryDate: '2026-10-01' });
  const results = await Promise.allSettled([refund(), refund()]);
  assert.equal(results.filter(r => r.status === 'fulfilled').length, 1);
  assert.match(results.find(r => r.status === 'rejected').reason.message, /returned 400$/);
  assert.equal((await request('/crm/revenue?from=2026-09-30&to=2026-09-30')).totals[0].net, 100);
  assert.equal((await request('/crm/revenue?from=2026-10-01&to=2026-10-01')).totals[0].net, -70);
  console.log('PASS concurrent cross-month refunds: exactly one of two requests accepted');
  await request('/crm/permissions/handover', 'POST', {
    fromUserId: 'legacy-a', toUserId: 'legacy-b', transferAll: false, customerIds: ['legacy-c']
  });
  await request('/crm/permissions/legacy-a', 'PUT', { grants: [] });
  assert.equal(sql(grants), '0');
  assert.equal(sql(owner), 'legacy-b');
  await stop();
  console.log('PASS old roles, customer and partial refund upgraded, handover and permission revocation saved');

  for (let restart = 1; restart <= 2; restart++) {
    // Also simulate a previous dynamic-grant installation that had no migration marker.
    if (restart === 2) sql('DROP TABLE crm_migration_state');
    await start();
    assert.equal(sql('SELECT COUNT(*) FROM users'), '4');
    assert.equal(sql("SELECT id, role FROM users WHERE role IN ('ADMIN','FOUNDER') ORDER BY id"), originalUsers);
    assert.equal(sql(grants), '0');
    assert.equal(sql(owner), 'legacy-b');
    assert.deepEqual((await request('/crm/permissions/legacy-a')).grants, []);
    const after = await request(report);
    assert.equal(after.entries[0].status, 'PARTIAL');
    assert.equal(after.totals[0].net, 800);
    assert.equal(after.totals[0].refunded, 200);
    await stop();
    console.log('PASS restart', restart, 'accounts stable, no stale grants, refund preserved');
  }
} finally {
  await stop();
  sql('DROP DATABASE ' + db, false);
  console.log('Removed isolated database', db);
}
