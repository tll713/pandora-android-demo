#!/usr/bin/env node
/**
 * 隔离 MySQL 8.0.45 万级（10,000 / 20,000 行）端到端性能压测脚本
 *
 * 特点：
 * 1. 创建独立临时库 pandora_perf_bench_<ts>，测试完成后自动 DROP，绝不污染现有 pandora 演示库；
 * 2. 使用最新构建的 Spring Boot JAR 在独立端口（默认 18088）运行；
 * 3. 实测 10k CSV 首次导入、10k CSV 幂等重导、10k 分页查询与流式导出、20k XLSX SAX 导入及 20k 分页查询耗时。
 */
import { spawn, execFileSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { mkdir, mkdtemp, readFile, rm, readdir } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const PORT = Number(process.env.BENCH_PORT || 18088);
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
  const base = 'C:\\Program Files\\MySQL';
  if (existsSync(base)) {
    for (const dir of await readdir(base)) {
      const candidate = path.join(base, dir, 'bin', 'mysql.exe');
      if (existsSync(candidate)) return candidate;
    }
  }
  throw new Error('mysql CLI not found on PATH or C:\\Program Files\\MySQL');
}

function runMysql(exe, user, pass, sql) {
  return execFileSync(exe, ['-u', user, `-p${pass}`, '-e', sql], {
    encoding: 'utf8',
    stdio: ['ignore', 'pipe', 'pipe']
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

async function uploadMultipart(token, filePath, mime) {
  const bytes = await readFile(filePath);
  const fd = new FormData();
  fd.append('file', new Blob([bytes], { type: mime }), path.basename(filePath));
  const res = await fetch(`${BASE}/crm/store/import-excel`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${token}` },
    body: fd
  });
  const data = await res.json();
  if (!res.ok) throw new Error(`Import failed (${res.status}): ${JSON.stringify(data)}`);
  return data;
}

async function getJson(token, endpoint) {
  const res = await fetch(`${BASE}${endpoint}`, {
    headers: { Authorization: `Bearer ${token}` }
  });
  const data = await res.json();
  if (!res.ok) throw new Error(`GET ${endpoint} failed (${res.status}): ${JSON.stringify(data)}`);
  return data;
}

async function getBinarySize(token, endpoint) {
  const res = await fetch(`${BASE}${endpoint}`, {
    headers: { Authorization: `Bearer ${token}` }
  });
  if (!res.ok) throw new Error(`GET ${endpoint} failed (${res.status})`);
  const buf = await res.arrayBuffer();
  return buf.byteLength;
}

async function main() {
  const dot = await loadDotEnv();
  const dbUser = process.env.PANDORA_DB_USERNAME || dot.PANDORA_DB_USERNAME || 'root';
  const dbPass = process.env.PANDORA_DB_PASSWORD || dot.PANDORA_DB_PASSWORD || '';
  const jwtSecret = process.env.PANDORA_JWT_SECRET || dot.PANDORA_JWT_SECRET || 'bench-only-secret-key-at-least-64-bytes-long-for-hs256-signing';
  const jarPath = path.join(ROOT, 'server', 'target', 'server-0.0.1-SNAPSHOT.jar');
  if (!existsSync(jarPath)) {
    throw new Error(`Missing built JAR at ${jarPath}. Run mvn -DskipTests package in server/ first.`);
  }

  const mysqlExe = await findMysqlExe();
  const tempDb = `pandora_perf_bench_${Date.now()}`;
  const tmpDir = await mkdtemp(path.join(os.tmpdir(), 'pandora-mysql-bench-'));
  let serverProc = null;

  try {
    console.log(`[1/4] Creating isolated MySQL database: ${tempDb}`);
    runMysql(mysqlExe, dbUser, dbPass, `CREATE DATABASE \`${tempDb}\` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;`);

    console.log('[2/4] Generating 10,000-row CSV and 20,000-row XLSX fixtures...');
    execFileSync(process.execPath, [path.join(ROOT, 'scripts', 'generate-mall-orders.mjs'), '--rows', '10000', '--format', 'csv', '--out', tmpDir], { stdio: 'inherit' });
    execFileSync(process.execPath, [path.join(ROOT, 'scripts', 'generate-mall-orders.mjs'), '--rows', '20000', '--format', 'xlsx', '--out', tmpDir, '--seed', '20261206'], { stdio: 'inherit' });

    const csv10k = path.join(tmpDir, 'mall-orders-10000.csv');
    const xlsx20k = path.join(tmpDir, 'mall-orders-20000.xlsx');

    console.log(`[3/4] Starting isolated Spring Boot server on port ${PORT}...`);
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
    serverProc.on('exit', code => {
      if (code && code !== 0) console.error('Benchmark server exited early:', code, logTail);
    });

    await waitForServer();

    let loginData = null;
    let token = null;
    for (let attempt = 1; attempt <= 6; attempt++) {
      const loginRes = await fetch(`${BASE}/auth/login`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ identifier: '13900000001', password: 'BenchAdmin!2026' })
      });
      loginData = await loginRes.json();
      token = loginData.token;
      if (token) break;
      await new Promise(r => setTimeout(r, 600));
    }
    if (!token) throw new Error('Bootstrap admin login failed: ' + JSON.stringify(loginData) + '\n' + logTail);

    console.log('[4/4] Running MySQL 8.0.45 benchmark suite...');
    const metrics = [];

    const m1 = await timed('10,000 行 CSV 首次导入', () => uploadMultipart(token, csv10k, 'text/csv'));
    metrics.push({ ...m1, detail: `订单+${m1.result.ordersCreated}/更新${m1.result.ordersUpdated}, 会员+${m1.result.membersCreated}` });

    const m2 = await timed('10,000 行 CSV 幂等重导', () => uploadMultipart(token, csv10k, 'text/csv'));
    metrics.push({ ...m2, detail: `订单+${m2.result.ordersCreated}/更新${m2.result.ordersUpdated}, 会员更新${m2.result.membersUpdated}` });

    const m3 = await timed('10k 数据 Web 客户分页查询 (page=1, size=20)', () => getJson(token, '/crm/summary/customers?page=1&size=20'));
    metrics.push({ ...m3, detail: `total=${m3.result.total}, items=${m3.result.items.length}` });

    const m4 = await timed('10k 数据 Web 业务分页查询 (page=1, size=20)', () => getJson(token, '/crm/summary/business?page=1&size=20&kind=MALL_ORDER'));
    metrics.push({ ...m4, detail: `total=${m4.result.total}, items=${m4.result.items.length}` });

    const m5 = await timed('10k 数据 Web 营收台账分页查询 (page=1, size=20)', () => getJson(token, '/crm/revenue?from=2026-10-01&to=2026-12-31&page=1&size=20'));
    metrics.push({ ...m5, detail: `total=${m5.result.total}, entries=${m5.result.entries.length}, totals=${m5.result.totals.length}` });

    const m6 = await timed('10k 数据 Web 营收 SXSSF 流式导出', () => getBinarySize(token, '/crm/revenue/export?from=2026-10-01&to=2026-12-31'));
    metrics.push({ ...m6, detail: `${(m6.result / 1024).toFixed(1)} KiB` });

    const m7 = await timed('10k 数据 Web 员工参与聚合导出', () => getBinarySize(token, '/crm/staff/participation/export'));
    metrics.push({ ...m7, detail: `${(m7.result / 1024).toFixed(1)} KiB` });

    const m8 = await timed('20,000 行 XLSX (SAX) 批量导入', () => uploadMultipart(token, xlsx20k, 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'));
    metrics.push({ ...m8, detail: `订单+${m8.result.ordersCreated}/更新${m8.result.ordersUpdated}, 会员+${m8.result.membersCreated}/更新${m8.result.membersUpdated}` });

    const m9 = await timed('20k 数据 Web 业务分页查询 (page=50, size=20)', () => getJson(token, '/crm/summary/business?page=50&size=20&kind=MALL_ORDER'));
    metrics.push({ ...m9, detail: `total=${m9.result.total}, items=${m9.result.items.length}` });

    const m10 = await timed('20k 数据 Web 营收分页查询 (page=50, size=20)', () => getJson(token, '/crm/revenue?from=2026-10-01&to=2026-12-31&page=50&size=20'));
    metrics.push({ ...m10, detail: `total=${m10.result.total}, entries=${m10.result.entries.length}` });

    console.log('\n=== MySQL 8.0.45 Isolated Performance Benchmark Results ===');
    for (const m of metrics) {
      console.log(`- ${m.label}: ${m.ms} ms (${m.detail})`);
    }
  } finally {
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
    await rm(tmpDir, { recursive: true, force: true }).catch(() => {});
  }
}

main().catch(err => {
  console.error(err);
  process.exit(1);
});
