#!/usr/bin/env node
/**
 * 隔离 MySQL 8.0.45 万级（10,000 条单月任务）端到端性能与 UI 压测脚本
 *
 * 特点：
 * 1. 创建独立临时库 pandora_task_bench_<ts>，测试完成后自动 DROP，绝不污染现有 pandora 演示库；
 * 2. 通过批量 SQL 在当月注入 10,000 条任务（其中 15 号集中 500 条用于验证 +N 溢出分页）；
 * 3. 使用最新打包的 Spring Boot JAR 在独立端口（默认 18089）启动服务，实测核心规模接口耗时，并用 Playwright 验证页面交互。
 */
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { existsSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { browserChannel, chromium } from './browser-test.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const PORT = Number(process.env.BENCH_TASK_PORT || 18089);
const BASE = `http://127.0.0.1:${PORT}/api`;

async function loadDotEnv() {
  const envPath = path.join(ROOT, '.env');
  const map = {};
  if (!existsSync(envPath)) return map;
  const text = await readFile(envPath, 'utf8');
  for (const line of text.split(/\r?\n/)) {
    const m = line.match(/^\s*([A-Z0-9_]+)=(.*)$/);
    if (m) map[m[1]] = m[2].trim();
  }
  return map;
}

async function findMysqlExe() {
  try {
    execFileSync('mysql', ['--version'], { stdio: 'ignore' });
    return 'mysql';
  } catch { /* fall through */ }
  const { readdir } = await import('node:fs/promises');
  const base = 'C:\\Program Files\\MySQL';
  if (existsSync(base)) {
    for (const dir of await readdir(base)) {
      const candidate = path.join(base, dir, 'bin', 'mysql.exe');
      if (existsSync(candidate)) return candidate;
    }
  }
  throw new Error('mysql CLI not found on PATH or C:\\Program Files\\MySQL');
}

function runMysql(exe, user, pass, sql, dbName = '') {
  const args = ['--default-character-set=utf8mb4', '-u', user, `-p${pass}`];
  if (dbName) args.push(dbName);
  return execFileSync(exe, args, {
    input: sql,
    encoding: 'utf8',
    stdio: ['pipe', 'pipe', 'pipe']
  });
}

async function waitForServer(timeoutMs = 45000) {
  const start = Date.now();
  while (Date.now() - start < timeoutMs) {
    try {
      const res = await fetch(`${BASE}/auth/me`);
      if (res.status === 401 || res.status === 403 || res.ok) return;
    } catch { /* waiting for boot */ }
    await new Promise(r => setTimeout(r, 400));
  }
  throw new Error(`Benchmark server did not start within ${timeoutMs}ms`);
}

async function timed(label, fn) {
  const t0 = performance.now();
  const result = await fn();
  const ms = Math.round(performance.now() - t0);
  return { label, ms, result };
}

async function getJson(token, endpoint) {
  const res = await fetch(`${BASE}${endpoint}`, {
    headers: { Authorization: `Bearer ${token}` }
  });
  const data = await res.json();
  if (!res.ok) throw new Error(`GET ${endpoint} failed (${res.status}): ${JSON.stringify(data)}`);
  return data;
}

function seed10kTasksSql(userId, yearMonth) {
  const priorities = ['HIGH', 'MEDIUM', 'LOW'];
  const statuses = ['TODO', 'DOING', 'DONE'];
  const batchSize = 1000;
  const statements = [];
  for (let offset = 0; offset < 10000; offset += batchSize) {
    const taskValues = [];
    const ownerValues = [];
    for (let i = 0; i < batchSize; i++) {
      const idx = offset + i;
      const day = idx < 500 ? 15 : ((idx % 28) + 1);
      const dayStr = `${yearMonth}-${String(day).padStart(2, '0')}`;
      const startAt = `${dayStr} 09:00:00`;
      const dueAt = `${dayStr} 18:00:00`;
      const id = `bench-t-${String(idx).padStart(5, '0')}`;
      const title = `BENCH-${String(idx).padStart(5, '0')} 压测任务`;
      const priority = priorities[idx % priorities.length];
      const status = idx < 50 ? 'TODO' : statuses[idx % statuses.length];
      const completedAt = status === 'DONE' ? `'${dueAt}'` : 'NULL';
      taskValues.push(`('${id}','${title}','万级任务压测明细 ${idx}','${priority}','${startAt}','${dueAt}','${status}','${userId}',NOW(),${completedAt},1,FALSE)`);
      ownerValues.push(`('${id}','${userId}')`);
    }
    statements.push(`INSERT INTO tasks (id,title,detail,priority,start_at,due_at,status,creator_id,created_at,completed_at,revision,deleted) VALUES ${taskValues.join(',')};`);
    statements.push(`INSERT INTO task_owners (task_id,user_id) VALUES ${ownerValues.join(',')};`);
  }
  statements.unshift(`UPDATE users SET gender = '男', id_number = '110101199001010011' WHERE id = '${userId}';`);
  return statements.join('\n');
}

function startUiProxy() {
  const appRoot = path.join(ROOT, 'pandora-app');
  const mimeMap = {
    '.html': 'text/html; charset=utf-8',
    '.js': 'text/javascript; charset=utf-8',
    '.css': 'text/css; charset=utf-8',
    '.json': 'application/json; charset=utf-8',
    '.svg': 'image/svg+xml',
    '.png': 'image/png'
  };
  const server = http.createServer(async (req, res) => {
    try {
      const reqUrl = new URL(req.url, 'http://127.0.0.1');
      if (reqUrl.pathname.startsWith('/api/')) {
        const headers = { ...req.headers };
        delete headers.host;
        delete headers.origin;
        delete headers.referer;
        const chunks = [];
        if (req.method !== 'GET' && req.method !== 'HEAD') {
          for await (const c of req) chunks.push(c);
        }
        const upstream = await fetch(`http://127.0.0.1:${PORT}${reqUrl.pathname}${reqUrl.search}`, {
          method: req.method,
          headers,
          body: chunks.length ? Buffer.concat(chunks) : undefined
        });
        const outHeaders = Object.fromEntries(upstream.headers.entries());
        delete outHeaders['transfer-encoding'];
        delete outHeaders['content-encoding'];
        delete outHeaders['content-length'];
        res.writeHead(upstream.status, outHeaders);
        if (reqUrl.pathname === '/api/notifications/stream') {
          res.end();
          return;
        }
        const buf = Buffer.from(await upstream.arrayBuffer());
        res.end(buf);
        return;
      }
      const rel = reqUrl.pathname === '/' ? '/index.html' : reqUrl.pathname;
      const target = path.resolve(appRoot, '.' + rel);
      if (!target.startsWith(appRoot + path.sep)) {
        res.writeHead(403).end();
        return;
      }
      const content = await readFile(target);
      res.writeHead(200, { 'Content-Type': mimeMap[path.extname(target)] || 'application/octet-stream' }).end(content);
    } catch {
      res.writeHead(404).end();
    }
  });
  return new Promise(resolve => server.listen(0, '127.0.0.1', () => resolve(server)));
}

async function main() {
  const dot = await loadDotEnv();
  const dbUser = process.env.PANDORA_DB_USERNAME || dot.PANDORA_DB_USERNAME || 'root';
  const dbPass = process.env.PANDORA_DB_PASSWORD || dot.PANDORA_DB_PASSWORD || '';
  const jwtSecret = process.env.PANDORA_JWT_SECRET || dot.PANDORA_JWT_SECRET || 'bench-only-secret-key-at-least-64-bytes-long-for-hs256-signing';
  const jarPath = path.join(ROOT, 'server', 'target', 'server-0.0.1-SNAPSHOT.jar');
  if (!existsSync(jarPath)) {
    throw new Error(`Missing built JAR at ${jarPath}. Run mvn package -DskipTests in server/ first.`);
  }

  const today = new Date().toLocaleDateString('sv-SE', { timeZone: 'Asia/Shanghai' });
  const yearMonth = today.slice(0, 7);
  const overflowDate = `${yearMonth}-15`;
  const mysqlExe = await findMysqlExe();
  const tempDb = `pandora_task_bench_${Date.now()}`;
  let serverProc = null;
  let uiServer = null;
  let browser = null;

  try {
    console.log(`[1/5] Creating isolated MySQL database: ${tempDb}`);
    runMysql(mysqlExe, dbUser, dbPass, `CREATE DATABASE \`${tempDb}\` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;`);

    console.log(`[2/5] Starting isolated Spring Boot server on port ${PORT}...`);
    const jdbcUrl = `jdbc:mysql://127.0.0.1:3306/${tempDb}?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai&characterEncoding=UTF-8&rewriteBatchedStatements=true`;
    serverProc = spawn('java', [
      '-Xms256m', '-Xmx1024m', '-jar', jarPath,
      `--server.port=${PORT}`,
      `--spring.datasource.url=${jdbcUrl}`,
      `--spring.datasource.username=${dbUser}`,
      `--spring.datasource.password=${dbPass}`,
      `--jwt.secret=${jwtSecret}`,
      '--pandora.demo-data.enabled=false',
      '--pandora.security.require-https=false',
      '--pandora.calendar.sync-enabled=false',
      '--pandora.crm.reminders-cron=-',
      '--pandora.bootstrap.enabled=true',
      '--pandora.bootstrap.phone=13900000001',
      '--pandora.bootstrap.password=BenchAdmin!2026'
    ], { cwd: ROOT, stdio: ['ignore', 'pipe', 'pipe'] });

    let logTail = '';
    serverProc.stdout.on('data', d => { logTail = (logTail + d.toString()).slice(-3000); });
    serverProc.stderr.on('data', d => { logTail = (logTail + d.toString()).slice(-3000); });

    await waitForServer();
    let loginData = {};
    for (let attempt = 0; attempt < 15; attempt++) {
      const loginRes = await fetch(`${BASE}/auth/login`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ identifier: '13900000001', password: 'BenchAdmin!2026' })
      });
      loginData = await loginRes.json();
      if (loginRes.ok && loginData.token && loginData.user?.id) break;
      await new Promise(r => setTimeout(r, 400));
    }
    const token = loginData.token;
    const adminId = loginData.user?.id;
    if (!token || !adminId) {
      let existingUsers = '';
      try { existingUsers = runMysql(mysqlExe, dbUser, dbPass, 'SELECT id, name, phone, role, department, enabled FROM users;', tempDb); } catch {}
      throw new Error('Bootstrap admin login failed: ' + JSON.stringify(loginData) + '\nUsers:\n' + existingUsers + '\n' + logTail);
    }

    console.log(`[3/5] Seeding 10,000 tasks into ${yearMonth} (${overflowDate} = 500+ tasks)...`);
    const seedTiming = await timed('MySQL 10,000 任务批量注入', () => {
      runMysql(mysqlExe, dbUser, dbPass, seed10kTasksSql(adminId, yearMonth), tempDb);
      return { inserted: 10000 };
    });

    console.log('[4/5] Benchmarking 10,000-task API endpoints...');
    const metrics = [{ ...seedTiming, detail: '10,000 rows + owners' }];

    const ws = await timed('GET /api/workspace?includeTasks=false', () => getJson(token, '/workspace?includeTasks=false'));
    const wsDb = ws.result.db || {};
    assert.equal((wsDb.tasks || []).length, 0);
    assert.ok((wsDb.taskSummary?.counts?.totalVisible ?? 0) >= 10000, 'Expected >=10,000 visible tasks in taskSummary');
    assert.ok((wsDb.taskSummary?.boardItems || []).length <= 20, 'Board items must be capped at 20');
    metrics.push({ ...ws, detail: `tasks=${(wsDb.tasks || []).length}, totalVisible=${wsDb.taskSummary.counts.totalVisible}, board=${wsDb.taskSummary.boardItems.length}` });

    const ms = await timed(`GET /api/calendar/month-summary?month=${yearMonth}`, () => getJson(token, `/calendar/month-summary?month=${yearMonth}`));
    assert.ok((ms.result.days?.[overflowDate]?.count ?? 0) >= 500);
    assert.ok((ms.result.days?.[overflowDate]?.items?.length ?? 0) <= 3);
    metrics.push({ ...ms, detail: `totalTasks=${ms.result.totalTasks}, ${overflowDate}.count=${ms.result.days[overflowDate].count}` });

    const dp = await timed(`GET /api/calendar/day-tasks?date=${overflowDate}&page=1&size=20`, () => getJson(token, `/calendar/day-tasks?date=${overflowDate}&page=1&size=20`));
    assert.equal(dp.result.items.length, 20);
    assert.ok(dp.result.total >= 500);
    metrics.push({ ...dp, detail: `items=${dp.result.items.length}, total=${dp.result.total}, pages=${dp.result.totalPages}` });

    const ts = await timed('GET /api/tasks/search?q=BENCH-00042&page=1&size=20', () => getJson(token, '/tasks/search?q=BENCH-00042&page=1&size=20'));
    assert.equal(ts.result.total, 1);
    assert.equal(ts.result.items[0].id, 'bench-t-00042');
    metrics.push({ ...ts, detail: `total=${ts.result.total}, hit=${ts.result.items[0].title}` });

    console.log('[5/5] Verifying Playwright UI rendering under 10,000 tasks...');
    uiServer = await startUiProxy();
    const uiUrl = `http://127.0.0.1:${uiServer.address().port}/index.html`;
    browser = await chromium.launch({ channel: browserChannel, headless: true });
    const context = await browser.newContext({ viewport: { width: 430, height: 932 }, locale: 'zh-CN', timezoneId: 'Asia/Shanghai' });
    const page = await context.newPage();
    const pageErrors = [];
    const failedApi = [];
    page.on('pageerror', e => pageErrors.push(e.message));
    page.on('console', msg => { if (msg.type() === 'error') pageErrors.push(msg.text()); });
    page.on('response', res => {
      if (res.url().includes('/api/') && res.status() >= 400) failedApi.push(`${res.status()} ${res.url()}`);
    });
    await page.addInitScript(({ t, uid }) => {
      localStorage.setItem('pandora.token', t);
      localStorage.setItem('pandora.tour.' + uid, '1');
    }, { t: token, uid: adminId });

    try {
      const uiLoad = await timed('Playwright 首页加载与看板渲染', async () => {
        await page.goto(uiUrl);
        await page.locator('[data-route=calendar]').first().waitFor({ state: 'visible', timeout: 8000 });
      });
      metrics.push({ ...uiLoad, detail: 'dashboard rendered without freeze' });

      const uiMonth = await timed('Playwright 月历 +N 弹窗与分页翻页', async () => {
        await page.locator('[data-route=calendar]').first().click();
        await page.locator(`[data-action=calendar-overflow][data-id="${overflowDate}"]`).first().click();
        await page.locator('#modal-title').getByText(/项任务/).waitFor({ timeout: 8000 });
        await page.locator('[data-action=calendar-day-next]').click();
        await page.locator('.list-pager').getByText(/第 2 \//).waitFor({ timeout: 8000 });
        await page.locator('[data-close]').click();
      });
      metrics.push({ ...uiMonth, detail: 'month summary + day pagination OK' });

      const uiSearch = await timed('Playwright 任务列表 250ms 防抖检索', async () => {
        await page.locator('[data-task-view=list]').click();
        await page.locator('[data-task-query]').fill('BENCH-00042');
        await page.getByText('BENCH-00042 压测任务').waitFor({ timeout: 8000 });
      });
      metrics.push({ ...uiSearch, detail: 'filtered to BENCH-00042' });
    } catch (uiErr) {
      const appHtml = await page.locator('#app').innerHTML().catch(() => '');
      throw new Error(`${uiErr.message}\nPageErrors: ${JSON.stringify(pageErrors)}\nFailedAPI: ${JSON.stringify(failedApi)}\nAppHTML: ${appHtml.slice(0, 600)}`);
    }

    assert.deepEqual(pageErrors, [], `Unexpected page errors: ${pageErrors.join('; ')}`);

    console.log('\n=== MySQL 8.0.45 10,000-Task End-to-End Benchmark Results ===');
    for (const m of metrics) {
      console.log(`- ${m.label}: ${m.ms} ms (${m.detail})`);
    }
  } finally {
    if (browser) await browser.close().catch(() => {});
    if (uiServer) await new Promise(resolve => uiServer.close(resolve));
    if (serverProc && !serverProc.killed) {
      serverProc.kill('SIGTERM');
      await new Promise(r => setTimeout(r, 1500));
      if (!serverProc.killed) serverProc.kill('SIGKILL');
    }
    try {
      runMysql(mysqlExe, dbUser, dbPass, `DROP DATABASE IF EXISTS \`${tempDb}\`;`);
      console.log(`Cleaned up isolated database: ${tempDb}`);
    } catch (e) {
      console.error(`Warning: failed to drop ${tempDb}:`, e.message);
    }
  }
}

main().catch(err => {
  console.error(err);
  process.exit(1);
});
