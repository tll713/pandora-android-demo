import test from 'node:test';
import assert from 'node:assert/strict';
import {
  USERS, userById, canSeeUser, canSeeTask, canManageTask, canDeleteTask, visibleTasks, visibleLogs,
  canEditLog, calendarDates, shiftCalendar, isOverdue, taskOccursOn, taskStartAt,
  calendarWeekLayout, calendarMonthLayout, logSections, composeLogSections
} from '../src/domain.js';

const manager = userById('manager'), lin = userById('lin'), zhou = userById('zhou');
const founder = userById('founder'), admin = userById('admin'), chen = userById('chen');
const task = (overrides = {}) => ({id:'t1', title:'验收任务', owners:['lin','zhou'], creator:'manager',
  priority:'high', startAt:'2026-10-12T09:00', dueAt:'2026-10-15T16:45', detail:'交付可评审初稿', deleted:false, ...overrides});

test('month spans stay connected in stable lanes while each day keeps its first three tasks', () => {
  const item = (id, start, end) => ({id, startAt:`${start}T09:00`, dueAt:`${end}T18:00`});
  const tasks = [item('long','2026-10-29','2026-11-12'), item('short','2026-11-02','2026-11-02'), item('third','2026-11-02','2026-11-03'), item('overflow','2026-11-02','2026-11-06')];
  const days = Array.from({length:7}, (_,i) => `2026-11-0${i+1}`);
  const layout = calendarWeekLayout(tasks, days, '2026-11');
  assert.equal(layout.segments.filter(s => s.task.id === 'long').length, 1);
  assert.equal(layout.segments.find(s => s.task.id === 'long').length, 7);
  assert.equal(layout.dates[1].overflow, 1);
  for (const {day, visible} of layout.dates) {
    const spans = layout.segments.filter(s => s.start <= day && s.end >= day);
    assert.deepEqual(spans.map(s => s.task.id).sort(), visible.map(t => t.id).sort());
    assert.equal(new Set(spans.map(s => s.lane)).size, spans.length);
    assert.ok(spans.length <= 3);
  }
  assert.deepEqual(calendarWeekLayout([], days, '2026-11').segments, []);
});

test('task and log visibility follows organization permissions', () => {
  const own = task(), other = task({id:'t2', owners:['chen'], creator:'chen'});
  assert.equal(canSeeTask(lin, own), true);
  assert.equal(canSeeTask(chen, own), false);
  assert.equal(canSeeTask(manager, own), true);
  assert.equal(canSeeTask(manager, other), false);
  assert.equal(canSeeTask(founder, other), true);
  const managerOnly = task({owners:['manager'],creator:'manager'});
  const shared = task({owners:['manager','zhou'],creator:'manager'});
  assert.equal(canSeeTask(zhou, managerOnly),false);
  assert.equal(canSeeTask(zhou, shared),true);
  assert.equal(canSeeUser(zhou,'manager'),false);
  assert.equal(canSeeUser(zhou,'lin'),true);
  assert.equal(canSeeUser(zhou,'chen'),false);
  assert.deepEqual(visibleTasks({tasks:[own,other]}, lin).map(t => t.id), ['t1']);
  const db = {logs:[{id:'l1',author:'lin'},{id:'l2',author:'zhou'},{id:'l3',author:'manager'},{id:'l4',author:'chen'}]};
  assert.deepEqual(visibleLogs(db, lin).map(l => l.id), ['l1']);
  assert.deepEqual(visibleLogs(db, zhou).map(l => l.id), ['l1','l2']);
  assert.deepEqual(visibleLogs(db, manager).map(l => l.id), ['l1','l2','l3']);
  assert.equal(visibleLogs(db, admin).length, 4);
});

test('only participating non-global managers can request deletion', () => {
  const own = task();
  assert.equal(canManageTask(manager, own), true);
  assert.equal(canDeleteTask(manager, own), false);
  assert.equal(canDeleteTask(manager, task({owners:['manager','lin']})), true);
  assert.equal(canDeleteTask(founder, own), true);
  assert.equal(canDeleteTask(admin, own), true);
  assert.equal(canDeleteTask(lin, own), false);
});

test('daily log editing is limited to the author and latest three local days', () => {
  const log = {author:'lin', date:'2026-10-14'};
  assert.equal(canEditLog(lin, log, new Date('2026-10-16T23:59:00')), true);
  assert.equal(canEditLog(lin, log, new Date('2026-10-17T00:00:00')), false);
  assert.equal(canEditLog(manager, log, new Date('2026-10-14T12:00:00')), false);
});

test('daily report template round-trips sections and preserves legacy free text', () => {
  const values = {content:'完成交付\n第二项进展', plan:'下周验收', issues:'需要设计协助'};
  assert.deepEqual(logSections(composeLogSections(values)), values);
  assert.deepEqual(logSections('旧日志\n保留原文'), {content:'旧日志\n保留原文',plan:'',issues:''});
  const legacyDemo = '今日完成\n推进客户端优化\n\n协作与待确认\n同步测试时间点\n\n下一步计划\n整理验收清单';
  assert.deepEqual(logSections(legacyDemo), {
    content: '推进客户端优化',
    plan: '整理验收清单',
    issues: '同步测试时间点'
  });
  const recomposed = composeLogSections(logSections(legacyDemo));
  assert.doesNotMatch(recomposed, /今日完成[\s\S]*今日完成/);
});

test('calendar handles leap month, Sunday alignment, week and year transitions', () => {
  const month = calendarDates('month', '2024-02-20');
  assert.equal(month[0], '2024-01-28');
  assert.equal(month.at(-1), '2024-03-09');
  assert.ok(month.includes('2024-02-29'));
  assert.deepEqual(calendarDates('week', '2026-10-14'), ['2026-10-11','2026-10-12','2026-10-13','2026-10-14','2026-10-15','2026-10-16','2026-10-17']);
  assert.equal(shiftCalendar('2026-01-31','month',1), '2026-02-28');
  assert.equal(shiftCalendar('2026-12-31','day',1), '2027-01-01');
});

test('overdue calculation uses minutes and ignores completed tasks', () => {
  const own = task({dueAt:'2026-10-14T18:30'});
  assert.equal(isOverdue(own, '2026-10-14T18:29'), false);
  assert.equal(isOverdue(own, '2026-10-14T18:31'), true);
  assert.equal(isOverdue({...own,status:'done'}, '2026-10-15T10:00'), false);
});

test('department manager only sees same-dept manager, team lead, and employee roles', () => {
  const extras = [
    { id: 'peer-mgr', name: '同部主管', role: 'DEPT_MANAGER', department: '产品设计部' },
    { id: 'same-founder', name: '同部创始人', role: 'FOUNDER', department: '产品设计部' },
    { id: 'same-admin', name: '同部管理员', role: 'ADMIN', department: '产品设计部' },
    { id: 'same-sh', name: '同部股东', role: 'SHAREHOLDER', department: '产品设计部' },
    { id: 'same-partner', name: '同部合伙人', role: 'PARTNER', department: '产品设计部' },
    { id: 'same-ops-p', name: '同部运营合伙人', role: 'OPERATIONS_PARTNER', department: '产品设计部' },
    { id: 'same-res-p', name: '同部资源合伙人', role: 'RESOURCE_PARTNER', department: '产品设计部' }
  ];
  const saved = USERS.length;
  USERS.push(...extras);
  try {
    assert.equal(canSeeUser(manager, 'peer-mgr'), true);
    assert.equal(canSeeUser(manager, 'zhou'), true);
    assert.equal(canSeeUser(manager, 'lin'), true);
    for (const u of extras.slice(1)) {
      assert.equal(canSeeUser(manager, u.id), false, `${u.role} must be hidden from DEPT_MANAGER`);
      assert.equal(canSeeTask(manager, task({ id: `t-${u.id}`, owners: [u.id], creator: u.id })), false);
    }
    const db = { logs: extras.map(u => ({ id: `l-${u.id}`, author: u.id })) };
    assert.deepEqual(visibleLogs(db, manager).map(l => l.id), ['l-peer-mgr']);
  } finally {
    USERS.length = saved;
  }
});

test('task intervals include both boundaries and preserve legacy start fallback', () => {
  const own = task();
  for (const date of ['2026-10-12','2026-10-15']) assert.equal(taskOccursOn(own,date), true);
  for (const date of ['2026-10-11','2026-10-16']) assert.equal(taskOccursOn(own,date), false);
  assert.equal(taskStartAt({dueAt:'2026-10-15T16:45'}), '2026-10-15T16:45');
});

test('month indexing preserves weekly layout and handles ten thousand tasks', () => {
  const dates = calendarDates('month', '2026-07-15');
  const sample = [task({id:'long',startAt:'2026-06-29T09:00',dueAt:'2026-07-20T18:00'}), task({id:'short',startAt:'2026-07-08T09:00',dueAt:'2026-07-09T18:00'})];
  const indexed = calendarMonthLayout(sample, dates, '2026-07');
  for (let week = 0; week < dates.length / 7; week++) {
    assert.deepEqual(indexed[week], calendarWeekLayout(sample, dates.slice(week * 7, week * 7 + 7), '2026-07'));
  }

  const bulk = Array.from({length:10000}, (_,i) => task({
    id:`bulk-${String(i).padStart(5,'0')}`, startAt:`2026-07-${String(i % 28 + 1).padStart(2,'0')}T09:00`,
    dueAt:`2026-07-${String(i % 28 + 1).padStart(2,'0')}T18:00`
  }));
  const started = performance.now();
  const layout = calendarMonthLayout(bulk, dates, '2026-07');
  const elapsed = performance.now() - started;
  assert.equal(layout.reduce((sum,week) => sum + week.dates.reduce((count,day) => count + day.visible.length + day.overflow,0),0), 10000);
  assert.ok(elapsed < 2000, `万级任务月索引耗时 ${elapsed.toFixed(1)}ms`);
});
