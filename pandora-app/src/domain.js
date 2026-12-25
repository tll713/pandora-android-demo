export const USERS = [
  { id: 'manager', name: '沈知夏', role: '部门主管', department: '产品设计部', avatar: '夏', color: 'green' },
  { id: 'lin', name: '林予安', role: '员工', department: '产品设计部', avatar: '安', color: 'blue' },
  { id: 'zhou', name: '周一鸣', role: '团队长', department: '产品设计部', avatar: '鸣', color: 'orange' },
  { id: 'chen', name: '陈嘉宁', role: '员工', department: '市场运营部', avatar: '宁', color: 'purple' },
  { id: 'founder', name: '许文清', role: '创始人', department: '管理中心', avatar: '清', color: 'green' },
  { id: 'admin', name: '系统管理员', role: '管理员', department: '管理中心', avatar: '管', color: 'gray' }
];
export const STATUS = { todo: '待开始', doing: '进行中', done: '已完成' };
export const PRIORITY = { high: '高优先级', medium: '中优先级', low: '低优先级' };
export const isDemoLog = log => log.demo === true || (log.demo == null && (log.id || '').startsWith('demo-log-'));
export const taskMatchesQuery = (task, query) => !query.trim() || `${task.title} ${task.detail || ''} ${namesForSearch(task.owners)}`.toLocaleLowerCase().includes(query.trim().toLocaleLowerCase());
const namesForSearch = owners => (owners || []).map(id => userById(id)?.name || id).join('、');
// Clip scheduled work to the selected local day; spanning tasks still have timed hours.
export function taskDayInterval(task, day) {
  if (!taskOccursOn(task, day)) return null;
  const start = taskStartAt(task), end = task.dueAt;
  const minutes = value => Number(value.slice(11,13)) * 60 + Number(value.slice(14,16));
  return { start: start.slice(0,10) < day ? 0 : minutes(start), end: end.slice(0,10) > day ? 1440 : minutes(end) };
}
export function taskDayLayout(tasks, day) {
  const entries = tasks.map(task => ({task, ...taskDayInterval(task, day)})).filter(entry => entry.start != null)
    .sort((a,b) => a.start - b.start || a.end - b.end || a.task.id.localeCompare(b.task.id));
  let cluster = [], ends = [], clusterEnd = -1;
  const finish = () => cluster.forEach(entry => { entry.columns = ends.length; });
  for (const entry of entries) {
    if (entry.start >= clusterEnd) { finish(); cluster = []; ends = []; }
    let lane = ends.findIndex(end => end <= entry.start);
    if (lane < 0) lane = ends.length;
    ends[lane] = Math.max(entry.end,entry.start + 36);
    entry.lane = lane; cluster.push(entry); clusterEnd = Math.max(...ends);
  }
  finish();
  return entries;
}
export function logSections(content = '') {
  const match = /^【今日完成】\n([\s\S]*?)\n\n【下一步计划】\n([\s\S]*?)\n\n【问题与协助】(?:\n([\s\S]*))?$/.exec(content);
  if (match) return { content: match[1], plan: match[2], issues: match[3] || '' };
  const legacy = /^今日完成\n([\s\S]*?)\n\n协作与待确认\n([\s\S]*?)\n\n下一步计划(?:\n([\s\S]*))?$/.exec(content);
  if (legacy) return { content: legacy[1], plan: legacy[3] || '', issues: legacy[2] || '' };
  return { content, plan: '', issues: '' };
}
export function composeLogSections(values) {
  return `【今日完成】\n${(values.content || '').trim()}\n\n【下一步计划】\n${(values.plan || '').trim()}\n\n【问题与协助】\n${(values.issues || '').trim()}`;
}
export const userById = id => USERS.find(u => u.id === id);
export const isManager = u => Boolean(u && ['管理员','创始人','部门主管','部门负责人','团队长','ADMIN','FOUNDER','DEPT_MANAGER','TEAM_LEAD'].includes(u.role));
export const isGlobal = u => ['管理员', '创始人', 'ADMIN', 'FOUNDER'].includes(u?.role);
export function dateKey(date = new Date()) {
  const d = new Date(date);
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
}
export function minuteKey(date = new Date()) {
  const d = new Date(date);
  return `${dateKey(d)}T${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`;
}
export function dayOffset(offset, from = new Date()) {
  const d = typeof from === 'string' ? new Date(`${from}T12:00:00`) : new Date(from);
  d.setDate(d.getDate() + offset); return dateKey(d);
}
export function isValidDate(v) {
  return /^\d{4}-\d{2}-\d{2}$/.test(v || '') && Number.isFinite(new Date(`${v}T12:00:00`).getTime()) && dateKey(`${v}T12:00:00`) === v;
}
export const isDeptManager = u => ['部门主管', '部门负责人', 'DEPT_MANAGER'].includes(u?.role);
export const isTeamLead = u => ['团队长', 'TEAM_LEAD'].includes(u?.role);
const isEmployee = u => ['员工', 'EMPLOYEE'].includes(u?.role);
const isDeptVisibleRole = u => isDeptManager(u) || isTeamLead(u) || isEmployee(u);
// 日志可见范围：创始人/管理员看全部；部门负责人看本部门主管/团队长/员工；团队长只看本部门员工；员工只看自己
export function canViewLog(u, authorId) {
  const author = userById(authorId);
  if (!u || !author) return false;
  if (isGlobal(u) || u.id === authorId) return true;
  if (isDeptManager(u)) return author.department === u.department && isDeptVisibleRole(author);
  if (isTeamLead(u)) return author.department === u.department && isEmployee(author);
  return false;
}
export const canSeeUser = canViewLog;
export const canSeeTask = (u, t) => Boolean(u && t && !t.deleted && (isGlobal(u) || t.creator === u.id || t.owners.includes(u.id) || t.owners.some(id => canSeeUser(u, id))));
export const canWorkOnTask = (u, t) => Boolean(canSeeTask(u, t) && t.owners.includes(u.id));
export const canManageTask = (u, t) => Boolean(isManager(u) && canSeeTask(u, t) && t.owners.every(id => canSeeUser(u, id)));
export const canDeleteTask = (u, t) => Boolean(canManageTask(u, t) && (isGlobal(u) || t.owners.includes(u.id)));
export const visibleTasks = (db, u) => db.tasks.filter(t => canSeeTask(u, t));
export const visibleLogs = (db, u) => (db.logs || []).filter(l => canViewLog(u, l.author));
export const isOverdue = (t, now = minuteKey()) => t.dueAt < now && t.status !== 'done';
export const taskStartAt = task => task.startAt || task.dueAt;
export const taskOccursOn = (task, day) => taskStartAt(task).slice(0,10) <= day && task.dueAt.slice(0,10) >= day;
const taskCalendarOrder = (a, b) => taskStartAt(a).localeCompare(taskStartAt(b)) || a.dueAt.localeCompare(b.dueAt) || a.id.localeCompare(b.id);
function calendarVisibleWeekLayout(days, tasksByDay, month, limit) {
  const dates = days.map(day => {
    const list = tasksByDay.get(day) || [];
    return { day, visible: list.slice(0, limit), overflow: Math.max(0, list.length - limit) };
  });
  const segments = [], lanes = Array(limit).fill(null);
  let laneCount = 0;
  dates.forEach(({ day, visible }, column) => {
    const ids = new Set(visible.map(task => task.id));
    lanes.forEach((segment, lane) => { if (segment && !ids.has(segment.task.id)) lanes[lane] = null; });
    for (const task of visible) {
      let lane = lanes.findIndex(segment => segment?.task.id === task.id);
      if (lane < 0) {
        lane = lanes.indexOf(null);
        const segment = { task, lane, column, length: 0, start: day, end: day };
        lanes[lane] = segment;
        segments.push(segment);
        laneCount = Math.max(laneCount, lane + 1);
      }
      lanes[lane].length++;
      lanes[lane].end = day;
    }
  });
  return { dates, segments, laneCount };
}
export function calendarWeekLayout(tasks, days, month, limit = 3) {
  const sorted = [...tasks].sort(taskCalendarOrder);
  const tasksByDay = new Map(days.map(day => [day, day.slice(0, 7) === month ? sorted.filter(task => taskOccursOn(task, day)) : []]));
  return calendarVisibleWeekLayout(days, tasksByDay, month, limit);
}
export function calendarMonthLayout(tasks, days, month, limit = 3) {
  const sorted = [...tasks].sort(taskCalendarOrder), tasksByDay = new Map(days.map(day => [day, []]));
  for (const task of sorted) {
    const first = taskStartAt(task).slice(0,10) > days[0] ? taskStartAt(task).slice(0,10) : days[0];
    const last = task.dueAt.slice(0,10) < days.at(-1) ? task.dueAt.slice(0,10) : days.at(-1);
    for (let day = first; day <= last; day = dayOffset(1, day)) {
      if (day.slice(0,7) === month && tasksByDay.has(day)) tasksByDay.get(day).push(task);
    }
  }
  return Array.from({length:Math.ceil(days.length / 7)}, (_,week) =>
    calendarVisibleWeekLayout(days.slice(week * 7, week * 7 + 7), tasksByDay, month, limit));
}
export function calendarMonthLayoutFromSummary(summaryDays = {}, days, month, limit = 3) {
  return Array.from({length:Math.ceil(days.length / 7)}, (_,week) => {
    const slice = days.slice(week * 7, week * 7 + 7);
    const tasksByDay = new Map(slice.map(day => [day, day.slice(0, 7) === month ? (summaryDays[day]?.items || []) : []]));
    const layout = calendarVisibleWeekLayout(slice, tasksByDay, month, limit);
    layout.dates = layout.dates.map(entry => {
      const count = entry.day.slice(0, 7) === month ? (summaryDays[entry.day]?.count ?? entry.visible.length) : 0;
      return { ...entry, overflow: Math.max(0, count - entry.visible.length) };
    });
    return layout;
  });
}
export function canReviewRequest(u, r) {
  return Boolean(u && u.enabled !== false && r && r.proposer !== u.id && r.status === 'pending' && (r.reviewers?.length ? r.reviewers.includes(u.id) : isGlobal(u)) && !(r.reviews || []).some(v => v.reviewer === u.id));
}
export const visibleRequests = (db, u) => db.requests.filter(r => isGlobal(u) || r.proposer === u?.id || r.reviewers?.includes(u?.id));
export const canEditLog = (u, l, now = new Date()) => Boolean(l && l.author === u?.id && l.date >= dayOffset(-2, now) && l.date <= dateKey(now));
export function shiftCalendar(anchor, mode, direction) {
  if (mode !== 'month') return dayOffset(direction * (mode === 'week' ? 7 : 1), anchor);
  const date = new Date(`${anchor}T12:00:00`), target = new Date(date.getFullYear(), date.getMonth() + direction, 1, 12);
  target.setDate(Math.min(date.getDate(), new Date(target.getFullYear(), target.getMonth() + 1, 0).getDate())); return dateKey(target);
}
export function calendarDates(mode, selectedDate) {
  const anchor = new Date(`${selectedDate}T12:00:00`);
  const first = mode === 'month' ? `${selectedDate.slice(0,7)}-01` : selectedDate;
  const start = dayOffset(-new Date(`${first}T12:00:00`).getDay(), first);
  const length = mode === 'month' ? Math.ceil((new Date(`${first}T12:00:00`).getDay() + new Date(anchor.getFullYear(),anchor.getMonth()+1,0).getDate()) / 7) * 7 + 7 : 7;
  return Array.from({length}, (_,i) => dayOffset(i,start));
}
