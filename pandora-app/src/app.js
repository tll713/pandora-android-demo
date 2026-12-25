import { createMobileCrm } from './crm.js';
import { pickDate, closeDatePicker, datePickerOpen } from './date-picker.js';
import {
  USERS, STATUS, PRIORITY, dateKey, dayOffset, userById, isManager, isGlobal,
  visibleTasks, visibleLogs, canManageTask, canDeleteTask, canWorkOnTask, canEditLog, canViewLog,
  visibleRequests, canReviewRequest, shiftCalendar, isOverdue, taskStartAt, taskOccursOn,
  calendarMonthLayout, calendarMonthLayoutFromSummary, logSections, composeLogSections, isDemoLog, taskMatchesQuery,
  taskDayLayout, isValidDate, canSeeUser, calendarDates
} from './domain.js';

const root = document.querySelector('#app'), modal = document.querySelector('#modal'), toast = document.querySelector('#toast');
const API = window.__PANDORA_API_BASE__ || (location.port === '5173' ? `${location.protocol}//${location.hostname}:8080/api` : '/api');

const state = { token: localStorage.getItem('pandora.token'), user: null, route: 'dashboard', filter: 'all',
  directoryMember: '', directoryTab: 'tasks', directoryQuery: '', directoryDate: dateKey(),
  directoryTaskFilters: {query:'',priority:'',filter:'all'}, directoryContacts: {}, directoryLoading: false, directoryError: '',
  calendarMode: 'month', calendarDate: dateKey(), todoDate: dateKey(), todoMode: 'week', logRange: '7', logQuery: '', logComments: {},
  logFrom: '', logTo: '', messageFilter: 'all',
  taskQuery: '', taskPriority: '', logHistoryLoaded: false, logLoading: false, logError: '', taskView: 'calendar', prevTaskView: 'calendar', db: null,
  calendarMetadata: { years: readCalendarCache(), loading: {}, errors: {} },
  calendarTasks: { ranges: {}, loading: {}, errors: {} },
  calendarMonthSummaries: { months: {}, loading: {}, errors: {} },
  taskSearch: { key: '', page: 1, items: [], total: 0, totalPages: 1, loading: false, error: '' },
  taskLookup: {},
  calendarLogs: { weeks: {}, loading: {}, errors: {} } };
const APP_VERSION = '0.5.40';
let observedToday = dateKey(), midnightTimer, deferredRender = false, deferredTodoDate = '', workspaceLoad = 0;
let todoDateVersion = 0;
let sessionCheck = null;
let taskSearchTimer = null;
let sseSource = null, sseTimer = null, sseBackoff = 2000;
const pushedNoticeIds = new Set();
let seededNoticeIds = false;
const avatarBlobCache = new Map();
const avatarLoading = new Set();
const busyActions = new Set();

function validCalendarMetadata(data, year) {
  return data?.year === Number(year) && typeof data.published === 'boolean'
    && data.holidays && !Array.isArray(data.holidays) && data.solarTerms && !Array.isArray(data.solarTerms)
    && Object.entries(data.holidays).every(([day,h]) => day.startsWith(`${year}-`) && h
      && typeof h.label === 'string' && ['holiday','workday'].includes(h.type))
    && Object.values(data.solarTerms).every(term => typeof term === 'string');
}
function readCalendarCache() {
  try {
    const entries = JSON.parse(localStorage.getItem('pandora.calendar') || '{}');
    return Object.fromEntries(Object.entries(entries).filter(([year,entry]) => validCalendarMetadata(entry?.data,year) && Number.isFinite(entry.updatedAt)));
  } catch { return {}; }
}
function refreshView() {
  if (document.body.classList.contains('todo-dragging') || datePickerOpen() || modal.open || root.querySelector('[data-form=todo] [name=title]')?.value.trim() || (root.contains(document.activeElement) && document.activeElement.closest('form'))) {
    deferredRender = true; return;
  }
  render(true);
}

// Use local midnight (including timezone/DST changes); resume/focus checks cover suspended WebViews.
function checkSystemDate() {
  const today = dateKey();
  if (today !== observedToday) {
    if (state.calendarDate === observedToday) state.calendarDate = today;
    if (state.todoDate === observedToday) {
      if (modal.open || root.querySelector('[data-form=todo] [name=title]')?.value.trim() || root.querySelector('[data-form=todo]')?.contains(document.activeElement)) deferredTodoDate ||= observedToday;
      else state.todoDate = today;
    }
    observedToday = today;
    if (state.user) refreshView();
  }
  clearTimeout(midnightTimer);
  const next = new Date(); next.setHours(24,0,0,0);
  midnightTimer = setTimeout(checkSystemDate, Math.max(1,next.getTime() - Date.now()));
}

// ============ API 客户端 ============
async function api(path, options = {}) {
  let res;
  const requestToken = state.token;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 8000);
  try {
    res = await fetch(API + path, {
      ...options,
      signal: controller.signal,
      headers: { 'Content-Type': 'application/json', ...(requestToken ? { Authorization: 'Bearer ' + requestToken } : {}), ...options.headers }
    });
  } catch {
    throw Object.assign(new Error('暂时无法连接服务，请检查网络连接后重试'), {status:0});
  } finally {
    clearTimeout(timer);
  }
  if (res.status === 401) {
    // Older servers can return 401 from their error dispatcher for a missing or
    // failed endpoint. Confirm the session before discarding a valid login.
    if (state.token !== requestToken) throw new Error('登录状态已变更，请重试');
    if (requestToken && path !== '/auth/me') {
      if (!sessionCheck || sessionCheck.token !== requestToken) {
        const promise = api('/auth/me').finally(() => {
          if (sessionCheck?.promise === promise) sessionCheck = null;
        });
        sessionCheck = { token: requestToken, promise };
      }
      await sessionCheck.promise;
      throw new Error('该功能暂时无法加载，请稍后重试');
    }
    logout(); throw new Error('登录已过期，请重新登录');
  }
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw Object.assign(new Error(data.error || '请求失败'), {status:res.status});
  return data;
}

async function loadWorkspace() {
  const token = state.token;
  const load = ++workspaceLoad;
  const dateVersion = todoDateVersion;
  const previousTasks = state.db?.tasks || [];
  const previousVersion = state.db?.taskVersion;
  const headers = {'X-Pandora-Workspace':'compact'};
  if (state.db?.taskVersion) headers['X-Pandora-Tasks-Version'] = state.db.taskVersion;
  const data = await api('/workspace?includeTasks=false', {headers});
  if (state.token !== token || load !== workspaceLoad) return;
  // History may have completed while this workspace request was in flight.
  const cachedLogs = state.logHistoryLoaded ? state.db?.logs || [] : [];
  // A snapshot requested before a confirmed move/undo must not restore old dates.
  if (dateVersion !== todoDateVersion) data.db.todos = state.db.todos;
  if (!Array.isArray(data.db.tasks)) {
    data.db.tasks = data.db.taskSummary?.boardItems || previousTasks;
  }
  state.user = data.user;
  state.db = data.db;
  if (data.db.tasks !== previousTasks || (data.db.taskVersion && data.db.taskVersion !== previousVersion)) {
    state.calendarTasks.ranges = {};
    state.calendarMonthSummaries.months = {};
  }
  if (state.logHistoryLoaded) {
    const logs = new Map(cachedLogs.map(log => [log.id, log]));
    for (const log of state.db.logs || []) logs.set(log.id, log);
    state.db.logs = [...logs.values()];
  }
  const notices = state.db.notifications || [];
  if (!seededNoticeIds) {
    notices.forEach(n => pushedNoticeIds.add(n.id));
    seededNoticeIds = true;
  } else {
    for (const n of notices) {
      if (!pushedNoticeIds.has(n.id)) {
        pushedNoticeIds.add(n.id);
        if (!n.readAt) notifyAndroidPush(n);
      }
    }
  }
  USERS.length = 0;
  USERS.push(...(state.db.members || []));
  if (modal.open && modal.dataset.task && !state.db.taskSearchApi && !visibleTasks(state.db, user()).some(task => task.id === modal.dataset.task)) close();
  updateDirectReviewerNote(modal.querySelector('[data-direct-reviewer]')?.closest('form'));
  await crm.updateAccess();
  if (state.token !== token || load !== workspaceLoad) return;
  if (state.db.notificationStreamApi) startNotificationStream();
}

function notifyAndroidPush(n) {
  if (!n || !n.id) return;
  try {
    if (typeof window.PandoraCrmDevice?.showSystemNotification === 'function') {
      window.PandoraCrmDevice.showSystemNotification(String(n.id), String(n.title || '潘多拉通知'), String(n.summary || ''));
    }
  } catch { /* Non-Android or permission denied. */ }
}

function stopNotificationStream() {
  clearTimeout(sseTimer); sseTimer = null;
  if (sseSource) { sseSource.close(); sseSource = null; }
}

async function startNotificationStream() {
  if (!state.token || !state.db?.notificationStreamApi || sseSource) return;
  const token = state.token;
  try {
    const res = await api('/notifications/stream-ticket', { method: 'POST' });
    if (state.token !== token || !res?.ticket || sseSource) return;
    const stream = new EventSource(`${API}/notifications/stream?ticket=${encodeURIComponent(res.ticket)}`);
    sseSource = stream;
    stream.addEventListener('connected', () => { sseBackoff = 2000; });
    stream.addEventListener('notification', event => {
      if (state.token !== token || !state.db) return;
      try {
        const notice = JSON.parse(event.data);
        if (!notice?.id) return;
        const list = state.db.notifications || [];
        if (!list.some(item => item.id === notice.id)) {
          state.db.notifications = [notice, ...list].slice(0, 200);
        }
        if (!pushedNoticeIds.has(notice.id)) {
          pushedNoticeIds.add(notice.id);
          if (!notice.readAt) notifyAndroidPush(notice);
        }
        if (modal.dataset.messages === 'list') { render(); openMessages(); }
        else refreshView();
      } catch { /* Ignore malformed SSE event. */ }
    });
    stream.onerror = () => {
      stream.close();
      if (sseSource === stream) sseSource = null;
      if (state.token !== token || document.hidden) return;
      const delay = sseBackoff;
      sseBackoff = Math.min(30000, sseBackoff * 2);
      clearTimeout(sseTimer);
      sseTimer = setTimeout(() => void startNotificationStream(), delay);
    };
  } catch {
    if (state.token !== token) return;
    const delay = sseBackoff;
    sseBackoff = Math.min(30000, sseBackoff * 2);
    clearTimeout(sseTimer);
    sseTimer = setTimeout(() => void startNotificationStream(), delay);
  }
}

function calendarTaskRange(mode = state.calendarMode, date = state.calendarDate, owner = '') {
  const dates = calendarDates(mode, date);
  return {from:dates[0], to:dates.at(-1), key:[owner, dates[0], dates.at(-1)].join(':')};
}
function directoryMonthOwner() {
  return state.taskView === 'directory' && state.directoryTab === 'month' && state.db?.taskSearchApi && state.db.calendarRangeApi
    && canSeeUser(user(), state.directoryMember) ? state.directoryMember : '';
}
function currentCalendarTasks() {
  const range = calendarTaskRange(), cached = state.calendarTasks.ranges[range.key];
  if (cached) return cached.tasks;
  return visibleTasks(state.db, user()).filter(task => task.owners.includes(user().id)
    && taskStartAt(task).slice(0,10) <= range.to && task.dueAt.slice(0,10) >= range.from);
}
async function loadCalendarTasks(force = false) {
  if (state.route !== 'calendar') return;
  const owner = directoryMonthOwner();
  if (state.taskView !== 'calendar' && !owner) return;
  const token = state.token;
  if (!owner && state.calendarMode === 'month' && state.db?.calendarMonthSummaryApi === true) {
    const month = state.calendarDate.slice(0, 7);
    const cache = state.calendarMonthSummaries;
    const updatedAt = cache.months[month]?.updatedAt || 0;
    if (cache.loading[month] || (!force && Date.now() - updatedAt < 30000)) return;
    cache.loading[month] = true;
    delete cache.errors[month];
    try {
      const summary = await api(`/calendar/month-summary?month=${encodeURIComponent(month)}`);
      if (state.token !== token) return;
      cache.months[month] = { ...summary, updatedAt: Date.now() };
    } catch (error) {
      if (state.token === token) cache.errors[month] = error.message;
    } finally {
      if (state.token === token) {
        delete cache.loading[month];
        if (state.calendarDate.slice(0, 7) === month) refreshView();
      }
    }
    return;
  }
  if (state.db?.calendarRangeApi !== true) return;
  const range = owner ? calendarTaskRange('month', state.directoryDate, owner) : calendarTaskRange();
  const cache = state.calendarTasks;
  const snapshot = state.db.tasks;
  const updatedAt = cache.ranges[range.key]?.updatedAt || 0;
  if (cache.loading[range.key] || (!force && Date.now() - updatedAt < 30000)) return;
  cache.loading[range.key] = true;
  delete cache.errors[range.key];
  try {
    const params = new URLSearchParams({from:range.from, to:range.to});
    if (owner) params.set('owner', owner);
    const tasks = await api('/calendar/tasks?' + params);
    if (state.token !== token || state.db.tasks !== snapshot) return;
    if (!Array.isArray(tasks)) throw new Error('日历任务数据格式无效');
    if (owner || state.db.calendarMonthSummaryApi) {
      cache.ranges[range.key] = { tasks, updatedAt: Date.now() };
    } else {
      const authorized = new Map(visibleTasks(state.db, user()).map(task => [task.id, task]));
      cache.ranges[range.key] = {tasks:tasks.filter(task => authorized.has(task.id)).map(task => {
        const current = authorized.get(task.id);
        return (current.revision ?? 0) > (task.revision ?? 0) ? current : {...current, ...task};
      }).filter(task => task.owners.includes(user().id) && taskStartAt(task).slice(0,10) <= range.to
        && task.dueAt.slice(0,10) >= range.from), updatedAt:Date.now()};
    }
  } catch (error) {
    if (state.token === token && state.db.tasks === snapshot) cache.errors[range.key] = error.message;
  } finally {
    if (state.token === token) {
      delete cache.loading[range.key];
      if (state.route === 'calendar' && owner && directoryMonthOwner() === owner
        && calendarTaskRange('month', state.directoryDate, owner).key === range.key) {
        if (state.db.tasks !== snapshot) void loadCalendarTasks();
        else refreshView();
      } else if (state.route === 'calendar' && !owner && state.taskView === 'calendar'
        && calendarTaskRange().key === range.key) refreshView();
    }
  }
}

function taskSearchActive() {
  return state.db?.taskSearchApi && state.route === 'calendar' && (state.taskView === 'list'
    || (state.taskView === 'directory' && state.directoryTab === 'tasks' && canSeeUser(user(), state.directoryMember)));
}
function taskSearchParams() {
  const { filter, priority, query } = taskFilters();
  const scope = state.taskView === 'directory' ? {owner:state.directoryMember} : {scope:'mine'};
  return new URLSearchParams({...scope, status:filter || 'all', priority:priority || 'all', q:query.trim(), size:'20'});
}
async function loadTaskSearch(page = 1) {
  if (!state.token || !taskSearchActive()) return;
  const params = taskSearchParams();
  const key = params.toString(), token = state.token;
  const previous = state.taskSearch;
  const samePage = previous.key === key && previous.page === page;
  const search = { key, page, items:samePage ? previous.items : [], total:samePage ? previous.total : 0,
    totalPages:samePage ? previous.totalPages : 1, loading:true, error:'' };
  state.taskSearch = search;
  params.set('page', page);
  refreshTaskListView();
  try {
    const result = await api('/tasks/search?' + params);
    if (state.token !== token || state.taskSearch !== search) return;
    search.items = result.items;
    search.items.forEach(task => { state.taskLookup[task.id] = task; });
    search.page = result.page;
    search.total = result.total;
    search.totalPages = result.totalPages;
  } catch (error) {
    search.error = error.message || '任务加载失败';
  } finally {
    search.loading = false;
    if (state.token === token && state.taskSearch === search) refreshTaskListView();
  }
}
function refreshTaskListView() {
  if (!taskSearchActive()) return;
  const panel = root.querySelector('.company-panel');
  if (!panel) return render(true);
  const queryEl = root.querySelector('[data-task-query]');
  const hadFocus = document.activeElement === queryEl;
  const start = queryEl?.selectionStart, end = queryEl?.selectionEnd;
  render(true);
  if (hadFocus) {
    const next = root.querySelector('[data-task-query]');
    if (next) { next.focus({preventScroll:true}); if (start != null) next.setSelectionRange(start, end); }
  }
}

// Statutory holidays and make-up workdays are announced year by year in China,
// so they are served by the backend instead of being compiled into the app.
async function loadCalendarMetadata(year, force = false) {
  const cache = state.calendarMetadata, token = state.token;
  const updatedAt = Math.max(cache.years[year]?.updatedAt || 0, cache.errors[year]?.at || 0);
  const age = Date.now() - updatedAt;
  if (cache.loading[year] || (!force && age >= 0 && age < 30000)) return;
  cache.loading[year] = true;
  delete cache.errors[year];
  try {
    const data = await api(`/calendar/metadata?year=${encodeURIComponent(year)}`);
    if (!validCalendarMetadata(data,year))
      throw new Error('日历安排数据格式无效');
    if (state.token !== token) return;
    cache.years[year] = { data, updatedAt: Date.now() };
    try { localStorage.setItem('pandora.calendar', JSON.stringify(cache.years)); } catch { /* Storage may be full or disabled. */ }
  } catch {
    if (state.token === token) cache.errors[year] = { at: Date.now() };
  } finally {
    delete cache.loading[year];
    if (state.token === token && state.route === 'calendar' && ['calendar','directory'].includes(state.taskView)) refreshView();
  }
}

async function loadCalendarWeekLogs(force = false) {
  if (state.db?.logSearchApi !== true || state.route !== 'calendar' || state.taskView !== 'calendar' || state.calendarMode !== 'week') return;
  if (state.calendarDate >= dayOffset(-6)) return;
  const dates = calendarDates('week', state.calendarDate);
  const from = dates[0], to = dates.at(-1), key = `${from}:${to}`;
  const cache = state.calendarLogs, token = state.token;
  if (cache.loading[key] || (!force && cache.weeks[key])) return;
  cache.loading[key] = true;
  delete cache.errors[key];
  refreshView();
  try {
    const params = new URLSearchParams({ author: user().id, from, to, page: '0' });
    const result = await api('/logs/search?' + params);
    if (state.token !== token) return;
    cache.weeks[key] = { items: Array.isArray(result?.items) ? result.items : [], updatedAt: Date.now() };
  } catch (error) {
    if (state.token === token) cache.errors[key] = error.message || '历史日志加载失败，请重试';
  } finally {
    if (state.token === token) {
      delete cache.loading[key];
      if (state.route === 'calendar' && state.taskView === 'calendar' && state.calendarMode === 'week') refreshView();
    }
  }
}

async function loadLogHistory() {
  if (state.db?.logSearchApi && (state.route === 'logs' || state.taskView === 'directory')) return searchLogs();
  if (state.logHistoryLoaded || state.logLoading) return;
  const token = state.token;
  state.logLoading = true; state.logError = ''; renderLogResults();
  try {
    const history = await api(`/logs/history?before=${dayOffset(-6)}${state.db?.logSearchApi ? '&compact=true' : ''}`);
    if (state.token !== token || !state.db) return;
    const logs = new Map((state.db.logs || []).map(log => [log.id, log]));
    for (const log of history) logs.set(log.id, log);
    state.db.logs = [...logs.values()];
    state.logHistoryLoaded = true;
  } catch (e) {
    if (state.token === token) { state.logError = '历史日志加载失败，请重试'; notify(e.message, true); }
  } finally {
    if (state.token === token) { state.logLoading = false; renderLogResults(); }
  }
}

let logSearch = null;
let logSearchTimer;
function logSearchParams() {
  const params = new URLSearchParams({to:state.logTo || dateKey()});
  if (state.route === 'logs') {
    params.set('author',user().id);
    const from = state.logFrom || (state.logRange === '7' ? dayOffset(-6) : state.logRange === '30' ? dayOffset(-29) : '');
    if (from) params.set('from',from);
    if (state.logQuery.trim()) params.set('keyword',state.logQuery.trim());
  } else {
    params.set('author',state.directoryMember);
    params.set('to',dateKey());
  }
  return params;
}
async function searchLogs(more = false) {
  const params = logSearchParams();
  const key = params.toString(), token = state.token;
  const previous = logSearch?.key === key ? logSearch : null;
  if (more && (!previous?.hasNext || previous.loading)) return;
  const page = more ? previous.page + 1 : 0;
  const current = {key,page,items:more ? previous.items : [],loading:true,hasNext:false,error:''};
  logSearch = current;
  refreshLogSearchView();
  try {
    params.set('page',page);
    const result = await api('/logs/search?' + params);
    if (state.token !== token || logSearch !== current) return;
    current.items = [...new Map([...current.items,...result.items].map(log => [log.id,log])).values()];
    current.hasNext = result.hasNext;
  } catch (error) {
    current.error = error.message;
    if (more) { current.page = previous.page; current.hasNext = true; }
  } finally {
    current.loading = false;
    if (state.token === token && logSearch === current) refreshLogSearchView();
  }
}
function refreshLogSearchView() {
  if (state.route === 'logs') renderLogResults();
  else if (state.route === 'calendar' && state.taskView === 'directory' && state.directoryTab === 'logs') refreshView();
}
function currentLogSearch() {
  return state.db.logSearchApi && logSearch?.key === logSearchParams().toString() ? logSearch : null;
}
const moreLogsButton = result => result?.hasNext && !result.loading ? button('加载更多','more-logs','','soft-button') : '';

async function save(action, message, { keepOpen = false } = {}) {
  const token = state.token;
  const activeDialog = modal.firstElementChild;
  const returnToMessages = !keepOpen && modal.open && modal.dataset.messages === 'request';
  try { await action(); }
  catch (e) {
    if (state.token === token) notify(e.status === 0 || e.status >= 500 ? '暂时无法确认是否已保存，请重试此操作' : e.message, true);
    return false;
  }
  if (state.token !== token) return false;
  if (!keepOpen && modal.firstElementChild === activeDialog) close();
  notify(message);
  await refreshAfterWrite(message, () => { render(keepOpen); if (returnToMessages && !modal.open) openMessages(); });
  return true;
}

const pendingWrites = new WeakMap();
async function submitWrite(form, path, values) {
  const body = JSON.stringify(values);
  const pending = pendingWrites.get(form);
  const key = pending?.path === path && pending.body === body
    ? pending.key
    : Array.from(crypto.getRandomValues(new Uint8Array(16)), byte => byte.toString(16).padStart(2,'0')).join('');
  pendingWrites.set(form,{path,body,key});
  const result = await api(path,{method:'POST',body,headers:{'Idempotency-Key':key}});
  pendingWrites.delete(form);
  return result;
}

async function refreshAfterWrite(message, update) {
  const token = state.token;
  try {
    await loadWorkspace();
    if (state.token !== token) return;
    await loadCalendarTasks(true);
    if (state.token === token) update();
    if (taskSearchActive()) void loadTaskSearch(state.taskSearch.page);
    if (state.route === 'logs' && state.db?.logSearchApi) void searchLogs();
  } catch {
    if (state.token === token) notify(`${message}，列表暂未刷新`, true, () => refreshAfterWrite(message, update), '重试刷新');
  }
}

async function submitOnce(form, operation) {
  if (form.dataset.submitting) return;
  form.dataset.submitting = 'true';
  const buttons = [...form.querySelectorAll('[type="submit"]')];
  const disabled = buttons.map(button => button.disabled);
  buttons.forEach(button => button.disabled = true);
  try { return await operation(); }
  finally {
    delete form.dataset.submitting;
    buttons.forEach((button,index) => button.disabled = disabled[index]);
    if (form.querySelector('[data-direct-reviewer]')) updateDirectReviewerNote(form);
  }
}

const logoutKey = 'pandora.logoutToken';
const pendingLogoutPrefix = 'pandora.pendingLogout.';
let revoking = false;
async function revokePendingSessions(timeoutMs = 8000) {
  if (revoking) return false;
  revoking = true;
  const limit = typeof timeoutMs === 'number' && Number.isFinite(timeoutMs) ? timeoutMs : 8000;
  let confirmed = true;
  try {
    for (const key of Object.keys(localStorage).filter(key => key.startsWith(pendingLogoutPrefix))) {
      try {
        const response = await fetch(API + '/auth/logout', {
          method:'POST', headers:{'Content-Type':'application/json'},
          body:JSON.stringify({logoutToken:localStorage.getItem(key)}),
          keepalive:true,
          signal:AbortSignal.timeout(limit)
        });
        if (response.ok || response.status === 400) localStorage.removeItem(key);
        else confirmed = false;
      } catch { confirmed = false; }
    }
    return confirmed;
  } finally { revoking = false; }
}
async function logoutOnDevice() {
  const token = localStorage.getItem(logoutKey);
  if (token) localStorage.setItem(pendingLogoutPrefix + token, token);
  await crm.revokeSession();
  let confirmed = true;
  if (token) {
    confirmed = await revokePendingSessions(1500);
  }
  logout();
  if (token) {
    notify(confirmed ? '已退出登录' : '已退出本机，联网后将确认服务端退出');
  }
}
function logout() {
  stopNotificationStream();
  pushedNoticeIds.clear();
  seededNoticeIds = false;
  avatarBlobCache.forEach(url => URL.revokeObjectURL(url));
  avatarBlobCache.clear();
  avatarLoading.clear();
  clearTimeout(taskSearchTimer);
  crm.reset(true);
  localStorage.removeItem('pandora.token');
  localStorage.removeItem(logoutKey);
  state.token = null; state.user = null; state.db = null; state.route = 'dashboard';
  clearTimeout(logSearchTimer); logSearch = null;
  state.logHistoryLoaded = false; state.logLoading = false; state.logError = ''; state.logRange = '7'; state.logQuery = '';
  state.directoryMember = ''; state.directoryTaskFilters={query:'',priority:'',filter:'all'}; state.directoryTab = 'tasks'; state.directoryQuery = '';
  state.directoryContacts = {}; state.directoryLoading = false; state.directoryError = '';
  state.taskQuery = ''; state.taskPriority = ''; state.filter = 'all'; state.taskView = 'calendar'; state.prevTaskView = 'calendar';
  state.calendarDate = dateKey(); state.calendarMode = 'month'; state.todoDate = dateKey(); state.todoMode = 'week'; state.directoryDate = dateKey();
  resetLogFilters(); state.messageFilter = 'all'; state.logComments = {};
  state.calendarMetadata = { years: {}, loading: {}, errors: {} };
  state.calendarTasks = { ranges: {}, loading: {}, errors: {} };
  state.calendarMonthSummaries = { months: {}, loading: {}, errors: {} };
  state.taskSearch = { key: '', page: 1, items: [], total: 0, totalPages: 1, loading: false, error: '' };
  state.taskLookup = {};
  state.calendarLogs = { weeks: {}, loading: {}, errors: {} };
  sessionCheck = null;
  busyActions.clear();
  close(); render();
}

const user = () => state.user || USERS.find(u => u.id === 'lin') || USERS[0];
const esc = (s = '') => String(s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
const names = owners => owners.map(id => userById(id)?.name || id).join('、');
const organizationRoleRank = member => ({FOUNDER:0,ADMIN:1,PARTNER:2,OPERATIONS_PARTNER:2,RESOURCE_PARTNER:3,DEPT_MANAGER:4,TEAM_LEAD:5,EMPLOYEE:6,SHAREHOLDER:7,'创始人':0,'系统管理员':1,'管理员':1,'合伙人':2,'运营合伙人':2,'资源合伙人':3,'部门主管':4,'部门负责人':4,'团队长':5,'员工':6,'股东':7}[member.role] ?? 8);
const organizationMemberOrder = (a,b) => organizationRoleRank(a) - organizationRoleRank(b) || a.name.localeCompare(b.name,'zh-CN');
const organizationDepartmentOrder = (a,b) => Number(b === '管理中心') - Number(a === '管理中心') || a.localeCompare(b,'zh-CN');
const stamp = value => new Date(value).toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false });
const shortDate = value => `${Number(value.slice(5, 7))}月${Number(value.slice(8, 10))}日`;
const dueText = value => `${value.slice(5, 10).replace('-', '月')}日 ${value.slice(11)}`;
const statusPill = s => `<span class="status status--${s}"><i></i>${STATUS[s]}</span>`;
const priorityPill = p => `<span class="priority priority--${p}">${PRIORITY[p]}</span>`;
const taskTag = task => (state.db?.tags || []).find(tag => tag.id === task.tagId);
// 每个标签用自己的颜色；没有选标签的任务按「长期任务」处理，用更淡的颜色。
const LONG_TERM_COLOR = '#edf1f7';
const LONG_TERM_FG = '#526078';
function taskPalette(task) {
  const tag = taskTag(task);
  if (!tag) return { bg: LONG_TERM_COLOR, fg: LONG_TERM_FG };
  const accent = /^#[0-9a-f]{6}$/i.test(tag.color || '') ? tag.color : '#64748b';
  const rgb = [1, 3, 5].map(offset => parseInt(accent.slice(offset, offset + 2), 16));
  const hex = values => '#' + values.map(v => Math.round(v).toString(16).padStart(2, '0')).join('');
  return { bg: hex(rgb.map(v => v * 0.12 + 255 * 0.88)), fg: hex(rgb.map(v => v * 0.44)), accent };
}
const tagBadge = task => `<span class="task-tag" style="${taskColorStyle(task)}">${esc(taskTag(task)?.name || '长期任务')}</span>`;
function tagChoices(name, selected = '') {
  const tags = state.db.tags || [];
  const tools = isGlobal(user()) ? `<div class="tag-tools">${button('＋ 新建', 'tag-new', '', 'soft-button')}<details><summary>编辑已有标签</summary><div class="tag-management">${tags.map(tag => `<div><span class="task-tag" style="${taskColorStyle({tagId:tag.id})}">${esc(tag.name)}</span>${button('编辑','tag-edit',tag.id,'text-button')}</div>`).join('')}</div></details></div><div class="tag-editor" hidden></div>` : '';
  return `<fieldset class="tag-choices"><legend>标签</legend><label class="tag-choice"><input type="radio" name="${name}" value="" ${!selected ? 'checked' : ''}>不选标签</label>${tags.map(tag => `<label class="tag-choice" style="${taskColorStyle({tagId: tag.id})}"><input type="radio" name="${name}" value="${esc(tag.id)}" ${selected === tag.id ? 'checked' : ''}><i style="background:${taskPalette({tagId: tag.id}).accent}"></i>${esc(tag.name)}</label>`).join('')}${tools}</fieldset>`;
}
const taskColorStyle = task => {
  const { bg, fg } = taskPalette(task);
  return `background:${bg};color:${fg};border-color:${bg}`;
};
const button = (label, action, id = '', cls = 'ghost-button') => `<button type="button" class="${cls}" data-action="${action}" data-id="${esc(id)}">${label}</button>`;
const TODO_COLORS = [['#557f6a','松绿'],['#5c7fa3','雾蓝'],['#b38b4d','麦金'],['#b27368','陶红'],['#7d8960','橄榄'],['#758291','岩灰']];
const hasTodoColor = todo => /^#[0-9a-f]{6}$/i.test(todo.color || '') && todo.color.toLowerCase() !== '#567c73';
function unusedTodoColor(used) {
  const preset = TODO_COLORS.find(([color]) => !used.has(color));
  if (preset) return preset[0];
  // Continue with muted hues when a day has more items than the preset palette.
  for (let i = 0; ; i++) {
    const hue = (i * 137.508 + 25) % 360, chroma = .29, light = .54;
    const part = n => {
      const k = (n + hue / 30) % 12;
      return Math.round(255 * (light - chroma * Math.max(-1, Math.min(k - 3, 9 - k, 1)))).toString(16).padStart(2,'0');
    };
    const color = `#${part(0)}${part(8)}${part(4)}`;
    if (!used.has(color)) return color;
  }
}
function todoDayColors(date) {
  const items = (state.db.todos || []).filter(todo => todo.date === date);
  const colors = new Map(items.filter(hasTodoColor).map(todo => [todo.id,todo.color.toLowerCase()]));
  const used = new Set(colors.values());
  for (const todo of items.filter(todo => !hasTodoColor(todo)).sort((a,b) => a.id.localeCompare(b.id))) {
    const color = unusedTodoColor(used); colors.set(todo.id,color); used.add(color);
  }
  return colors;
}
function todoColorStyle(todo) {
  const color = hasTodoColor(todo) ? todo.color : todoDayColors(todo.date).get(todo.id) || TODO_COLORS[0][0];
  const rgb = [1,3,5].map(i => parseInt(color.slice(i,i+2),16));
  const hex = values => '#' + values.map(v => Math.round(v).toString(16).padStart(2,'0')).join('');
  return `--todo-accent:${color};--todo-bg:${hex(rgb.map(v => v * .1 + 255 * .9))};--todo-ink:${hex(rgb.map(v => v * .44))}`;
}
function todoColorChoices(selected = unusedTodoColor(new Set(todoDayColors(state.todoDate).values()))) {
  const colors = TODO_COLORS.some(([color]) => color === selected) ? TODO_COLORS : [...TODO_COLORS,[selected,'自定义']];
  return `<fieldset class="todo-colors"><legend>事项颜色</legend>${colors.map(([color,label]) => `<label class="todo-swatch" title="${label}" style="--swatch:${color}"><input type="radio" name="color" value="${esc(color)}" ${color === selected ? 'checked' : ''} aria-label="${label}"><span aria-hidden="true"></span></label>`).join('')}</fieldset>`;
}
function todoColorForm(id) {
  const todo = (state.db.todos || []).find(t => t.id === id);
  if (!todo) return;
  open('事项颜色', `<form class="modal-form" data-form="todo-color" data-id="${esc(id)}"><p>${esc(todo.title)}</p>${todoColorChoices(todoDayColors(todo.date).get(todo.id))}<button class="primary-button" type="submit">保存颜色</button></form>`);
}
function formatLogTodoLines(todos, limit = 2800) {
  const lines = [];
  let length = 0;
  for (const todo of todos) {
    const line = `• ${todo.title}：`;
    const nextLength = length + (lines.length ? 1 : 0) + line.length;
    if (nextLength > limit) break;
    lines.push(line);
    length = nextLength;
  }
  return lines.join('\n');
}
function insertLogTodos() {
  const form = modal.querySelector('[data-form="log"]');
  if (!form) return;
  const content = form.elements.content;
  const titles = (state.db.todos || []).filter(t => t.date === form.elements.date.value).map(t => t.title);
  const missing = titles.filter(title => !content.value.split('\n').some(line => {
    const normalized = line.replace(/^\s*[-•]\s*/, '').trim();
    return normalized === `${title}：` || normalized.startsWith(`${title}：`);
  }));
  const value = [content.value.trimEnd(), ...missing.map(title => `• ${title}：`)].filter(Boolean).join('\n');
  if (value.length > content.maxLength) return notify('带入后超出字数限制，请精简正文后重试',true);
  content.value = value; content.focus(); content.setSelectionRange(value.length,value.length);
}
function notify(text, error = false, action = null, actionLabel = '撤销') {
  toast.textContent = text; toast.dataset.type = error ? 'error' : 'success'; toast.classList.add('toast--show');
  if (action) {
    const control = document.createElement('button'); control.type = 'button'; control.textContent = actionLabel;
    control.onclick = async () => { control.disabled = true; await action(); };
    toast.append(control);
  }
  clearTimeout(notify.timer); notify.timer = setTimeout(() => toast.classList.remove('toast--show'), action ? 10000 : 3000);
}
function open(title, body) {
  modal.classList.remove('todo-dialog', 'request-dialog--review');
  modal.dataset.log = '';
  modal.dataset.task = '';
  modal.dataset.todo = '';
  modal.dataset.messages = '';
  modal.innerHTML = `<div class="modal-head"><h2 id="modal-title">${esc(title)}</h2><button class="icon-button" aria-label="关闭" data-close>×</button></div>${body}`;
  if (!modal.open) modal.showModal();
  modal.scrollTop = 0;
}
function close() {
  const fromMessages = Boolean(modal.dataset.messages);
  modal.close(); modal.innerHTML = ''; modal.dataset.messages = '';
  if (deferredTodoDate && state.todoDate === deferredTodoDate) state.todoDate = dateKey();
  deferredTodoDate = '';
  checkSystemDate();
  if (deferredRender) render(true);
  if (fromMessages) root.querySelector('[data-action="messages-open"]')?.focus();
}
function avatarEndpoint(url) {
  if (!url) return '';
  return url.startsWith('/api/') ? API + url.slice(4) : url;
}
function hydrateAvatars() {
  if (!state.token) return;
  const token = state.token;
  root.querySelectorAll('[data-avatar-url]').forEach(el => {
    const url = el.dataset.avatarUrl;
    if (!url) return;
    if (avatarBlobCache.has(url)) {
      el.innerHTML = `<img src="${esc(avatarBlobCache.get(url))}" alt="">`;
      el.removeAttribute('data-avatar-url');
      return;
    }
    if (avatarLoading.has(url)) return;
    avatarLoading.add(url);
    fetch(avatarEndpoint(url), { headers: { Authorization: 'Bearer ' + token } })
      .then(res => (res.ok ? res.blob() : null))
      .then(blob => {
        if (!blob || state.token !== token) return;
        const blobUrl = URL.createObjectURL(blob);
        avatarBlobCache.set(url, blobUrl);
        root.querySelectorAll('[data-avatar-url]').forEach(node => {
          if (node.dataset.avatarUrl === url) {
            node.innerHTML = `<img src="${esc(blobUrl)}" alt="">`;
            node.removeAttribute('data-avatar-url');
          }
        });
      })
      .catch(() => {})
      .finally(() => avatarLoading.delete(url));
  });
}
function avatar(u, className = 'avatar') {
  if (u.avatarData) return `<span class="${className}"><img src="${esc(u.avatarData)}" alt=""></span>`;
  if (u.avatarUrl) {
    const cached = avatarBlobCache.get(u.avatarUrl);
    if (cached) return `<span class="${className}"><img src="${esc(cached)}" alt=""></span>`;
    return `<span class="${className}" data-avatar-url="${esc(u.avatarUrl)}">${esc(u.avatar || u.name?.slice(-1) || '?')}</span>`;
  }
  return `<span class="${className}">${esc(u.avatar || u.name?.slice(-1) || '?')}</span>`;
}
function person(u) { return `<span class="person">${avatar(u, `avatar avatar--${u.color || 'blue'}`)}<span><b>${esc(u.name)}</b><small>${esc(u.roleName || u.role)}</small></span></span>`; }
function head(title, detail, action = '', className = '') { return `<section class="page-head ${esc(className)}"><div><span class="eyebrow">${dateKey()}</span><h1>${title}</h1><p class="lede">${detail}</p></div>${action}</section>`; }
function panel(title, content, action = '') { return `<section class="panel"><div class="panel-head"><h2>${title}</h2>${action}</div>${content}</section>`; }
const empty = text => `<div class="empty-state"><span class="empty-icon">✓</span><p>${text}</p></div>`;

// ============ 页面组件 ============
function taskCard(t) {
  return `<article class="task-card"><button class="task-open" data-action="task" data-id="${esc(t.id)}"><div class="task-card-top">${statusPill(t.status)}${priorityPill(t.priority)}</div><h3>${esc(t.title)}</h3><p>${esc(t.detail)}</p><div class="task-meta"><span>负责人 · ${esc(names(t.owners))}</span><span class="due ${isOverdue(t) ? 'due--late' : ''}">${isOverdue(t) ? '已逾期 · ' : '截止 · '}${dueText(t.dueAt)}</span></div></button></article>`;
}
function reportContent(content) {
  const sections = logSections(content);
  if (sections.content === content) return `<p class="log-content">${esc(content)}</p>`;
  return `<div class="report-sections">${[['今日完成',sections.content],['下一步计划',sections.plan],['问题与协助',sections.issues]].map(([title,text]) => `<section><h4>${title}</h4><p class="log-content">${esc(text || '未填写')}</p></section>`).join('')}</div>`;
}
function logCard(l) { const author = userById(l.author); return `<article class="log-card"><div class="log-card-top"><b>${esc(author?.name)}</b><span>${l.date}${l.date === dateKey() ? ' · 今天' : ''}</span></div><small class="log-author-info">${esc(author?.department || '')} · ${esc(author?.roleName || author?.role || '')}</small>${isDemoLog(l) ? '<p class="demo-log-note">演示记录 · 不计入提交统计</p>' : ''}<h3>${button(esc(l.title), 'log', l.id, 'log-title-button')}</h3>${l.tagId ? tagBadge(l) : ''}${l.excerpt === undefined ? reportContent(l.content) : `<p class="log-content">${esc(l.excerpt)}</p>`}${l.versions?.length ? `<small>保留 ${l.versions.length} 次修改记录</small>` : ''}</article>`; }

function loginPage() {
  return `<div class="login-page"><div class="login-card"><div class="brand login-brand"><span class="brand-mark">P</span><strong>潘多拉</strong></div><h1>欢迎回来</h1><p class="login-sub">登录你的工作账号</p><form data-form="login"><label>手机号或姓名<input name="identifier" required autocomplete="username" placeholder="请输入手机号或姓名"></label><label>密码<input type="password" name="password" required autocomplete="current-password" placeholder="请输入密码"></label><button class="primary-button login-button" type="submit">登录</button></form><p class="help-note">账号由公司管理员创建，无法登录时请联系管理员。</p></div></div>`;
}

function profileCompletePage() {
  const u = user();
  return `<div class="login-page"><div class="login-card profile-card"><div class="brand login-brand"><span class="brand-mark">P</span><strong>潘多拉</strong></div><div class="profile-warning"><span class="warning-icon">⚠</span><div><h2>请完善个人信息</h2><p>请补充个人资料；部门和手机号由管理员维护</p></div></div><form class="modal-form" data-form="profile"><label>姓名<input name="name" value="${esc(u.name || '')}" maxlength="30" required></label><label>手机号<input name="phone" value="${esc(u.phone || '')}" readonly></label><label>性别<select name="gender" required><option value="">请选择</option><option value="男" ${u.gender === '男' ? 'selected' : ''}>男</option><option value="女" ${u.gender === '女' ? 'selected' : ''}>女</option><option value="其他" ${u.gender === '其他' ? 'selected' : ''}>其他</option></select></label><label>身份证号<input name="idNumber" value="${esc(u.idNumber || '')}" maxlength="18" required placeholder="请输入 18 位身份证号"></label><label>部门<input value="${esc(u.department || '待管理员分配')}" readonly></label><button class="primary-button login-button" type="submit">提交并进入</button></form><button class="text-button" data-action="logout">退出登录</button></div></div>`;
}

function dashboard() {
  const summary = state.db.taskSummary;
  const tasks = visibleTasks(state.db, user());
  const myTasks = summary ? (summary.boardItems || []) : tasks.filter(t => t.owners.includes(user().id) && t.status !== 'done').slice(0, 20);
  const pendingCount = summary?.counts?.pending ?? tasks.filter(t => t.owners.includes(user().id) && t.status !== 'done').length;
  const highlights = state.db.highlights || [];
  const company = highlights.filter(h => h.kind === 'company' && h.enabled !== false).sort((a, b) => a.position - b.position).slice(0, 10);
  const today = dateKey();
  const highlightRows = list => list.map(h => `<button class="tile-row" data-action="highlight" data-id="${esc(h.id)}"><span class="tile-rank">${String(h.position).padStart(2,'0')}</span><span class="tile-row-main"><b>${esc(h.title)}</b><small>${esc(h.content)}</small></span></button>`).join('');
  const chevron = '<svg class="tile-arrow" viewBox="0 0 24 24" width="18" height="18" aria-hidden="true" focusable="false"><path d="M9 5l7 7-7 7" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/></svg>';
  const tile = (title, action, content, count) => `<section class="dashboard-tile"><header><div>${count ? `<span>${count}</span>` : ''}<h2>${title}</h2></div><button class="tile-open" data-action="${action}" ${action === 'todo-calendar' ? `aria-expanded="${state.todoMode === 'month'}" aria-label="${state.todoMode === 'month' ? '收起月视图' : '展开月视图'}"` : `aria-label="打开${title}"`}>${chevron}</button></header><div class="tile-content${action === 'todo-calendar' ? '' : ' tile-scroll'}"${action === 'todo-calendar' ? '' : ` role="region" aria-label="${title}列表，可上下滑动" tabindex="0"`}>${content}</div></section>`;
  const taskRows = (list, emptyText) => list.length ? list.map(t => `<button class="tile-row" data-action="task" data-id="${esc(t.id)}"><span class="tile-marker tile-marker--${t.priority}"></span><span class="tile-row-main"><b>${esc(t.title)}</b><small>${STATUS[t.status]} · ${dueText(t.dueAt)}</small></span></button>`).join('') : `<p class="tile-empty">${emptyText}</p>`;
  const unread = unreadMessages();
  const messageButton = `<button class="dashboard-messages" data-action="messages-open" aria-label="消息${unread ? `，${unread} 条未读` : ''}" aria-haspopup="dialog"><svg viewBox="0 0 24 24" width="22" height="22" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M18 8a6 6 0 0 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9M10 21h4"/></svg><span>消息</span>${unread ? `<em class="message-badge" aria-hidden="true">${unread > 99 ? '99+' : unread}</em>` : ''}</button>`;
  return `<section class="dashboard-page"><header class="dashboard-head"><div><span class="eyebrow">${dateKey()}</span><h1>你好，${esc(user().name)}</h1></div>${messageButton}</header><div class="dashboard-grid">` +
    tile('事件纪', 'company-highlights', (highlightRows(company) || '<p class="tile-empty">暂无重要事项</p>'), String(company.length).padStart(2, '0')) +
    tile('任务看板', 'all-tasks', taskRows(myTasks, '暂无派发给你的任务'), String(pendingCount).padStart(2, '0')) +
    tile('每日事项', 'todo-calendar', todoCalendarHtml(true), '') +
    `</div></section>`;
}

// ============ 每日事项 ============
function todoCalendarHtml(compact = false) {
  const [year, month] = state.todoDate.split('-').map(Number);
  const first = new Date(year, month - 1, 1);
  const isMonth = state.todoMode === 'month';
  const selected = new Date(`${state.todoDate}T12:00:00`);
  const start = isMonth ? new Date(year, month - 1, 1 - first.getDay()) : new Date(year, month - 1, selected.getDate() - selected.getDay());
  const todos = state.db.todos || [];
  const daysInMonth = new Date(year,month,0).getDate();
  const cells = Array.from({ length: isMonth ? Math.ceil((first.getDay()+daysInMonth)/7)*7 : 7 }, (_, i) => {
    const d = new Date(start.getFullYear(), start.getMonth(), start.getDate() + i);
    const key = dateKey(d);
    const items = todos.filter(t => t.date === key);
    return `<article class="todo-month-cell ${d.getMonth() === month - 1 ? '' : 'is-out'} ${key === state.todoDate ? 'is-selected' : ''} ${key === dateKey() ? 'is-today' : ''}" data-todo-drop="${key}" data-past="${key < dateKey()}"><button class="todo-date" data-action="todo-select" data-id="${key}" aria-pressed="${key === state.todoDate}" aria-label="查看 ${key} 事项">${d.getDate()}</button>${isMonth ? items.slice(0, 3).map(t => `<button style="${todoColorStyle(t)}" class="todo-drag-item ${t.done ? 'is-done' : ''}" draggable="true" data-todo-drag="${esc(t.id)}" data-action="todo-reschedule" data-id="${esc(t.id)}" title="${esc(t.title)}；长按拖动可改期">${esc(t.title)}</button>`).join('') : `<span class="todo-date-count">${items.length ? `${items.length} 项` : ''}</span>`}${isMonth && items.length > 3 ? `<button class="calendar-more" data-action="todo-overflow" data-id="${key}" aria-label="查看 ${key} 全部 ${items.length} 项事项">+${items.length - 3}</button>` : ''}</article>`;
  }).join('');
  return `<div class="todo-calendar todo-calendar--${state.todoMode}" id="todo-calendar">
    <header class="todo-cal-head"><button class="icon-button" data-action="todo-month-prev" aria-label="${isMonth ? '上个月' : '上一周'}">‹</button><button class="todo-month-title" data-action="todo-jump" aria-label="选择事项日期">${year} 年 ${month} 月</button><button class="text-button" data-action="todo-today">今天</button><button class="icon-button" data-action="todo-month-next" aria-label="${isMonth ? '下个月' : '下一周'}">›</button></header>
    <div class="todo-grid-scroll"${isMonth ? ' role="region" aria-label="事项月历，可左右滑动" tabindex="0"' : ''}><div class="todo-grid-inner"><div class="todo-week">${['日', '一', '二', '三', '四', '五', '六'].map(w => `<span>${w}</span>`).join('')}</div>
    <div class="todo-grid">${cells}</div></div></div>
    ${todoDayHtml()}<p class="todo-drag-tip">${compact ? '长按事项拖到其他日期，或点开事项改期' : '拖动事项到其他日期，也可使用“改期”'}</p>
  </div>`;
}

function todoDayHtml() {
  const dayTodos = (state.db.todos || []).filter(t => t.date === state.todoDate).sort((a, b) => Number(a.done) - Number(b.done));
  const done = dayTodos.filter(t => t.done).length;
  return `<section class="todo-day">
      <div class="todo-day-head"><b>${shortDate(state.todoDate)} 事项</b><span>${dayTodos.length ? `${done}/${dayTodos.length} 已完成` : '暂无事项'}</span></div>
      <div class="todo-list">${dayTodos.map(t => `<div style="${todoColorStyle(t)}" class="todo-item ${t.done ? 'is-done' : ''}" draggable="true" data-todo-drag="${esc(t.id)}"><button class="todo-check" data-action="todo-toggle" data-id="${esc(t.id)}" aria-label="切换完成">${t.done ? '✓' : ''}</button><button class="todo-item-title" data-action="todo-reschedule" data-id="${esc(t.id)}">${esc(t.title)}</button>${button('颜色', 'todo-color', t.id, 'text-button todo-color-button')}${button('改期', 'todo-reschedule', t.id, 'text-button')}<button class="todo-remove" data-action="todo-delete" data-id="${esc(t.id)}" aria-label="删除事项">×</button></div>`).join('') || '<p class="panel-note">这一天还没有事项</p>'}</div>
      <form class="todo-form" data-form="todo" data-date="${state.todoDate}"><input name="title" maxlength="120" required placeholder="添加事项，例如：提交周报"><button class="soft-button" type="submit">添加</button></form>
    </section>`;
}

function openTodoDay(date = state.todoDate) {
  state.todoDate = date;
  render(true);
  open(`${shortDate(date)} · 全部事项`, `<div class="todo-day-details">${todoDayHtml()}</div>`);
  modal.dataset.todo = 'overflow';
  modal.classList.add('todo-dialog');
}

function refreshTodoDialog() {
  if (modal.open && modal.dataset.todo) {
    if (modal.dataset.todo === 'overflow') openTodoDay();
  }
}

function shiftTodoMonth(delta) {
  const [year, month] = state.todoDate.split('-').map(Number);
  state.todoDate = state.todoMode === 'week' ? dayOffset(delta * 7, state.todoDate) : dateKey(new Date(year, month - 1 + delta, Math.min(Number(state.todoDate.slice(-2)),new Date(year,month+delta,0).getDate())));
  render(true);
  scrollTodoSelection();
}

// 月视图在窄屏上可横向滑动，选中日期变化后把它滚到可视区域，避免总停在 1、2 号所在的左侧列。
function scrollTodoSelection() {
  const scroll = root.querySelector('#todo-calendar .todo-grid-scroll');
  const cell = scroll?.querySelector('.todo-month-cell.is-selected');
  if (!scroll || !cell || scroll.scrollWidth <= scroll.clientWidth + 1) return;
  const cellRect = cell.getBoundingClientRect(), scrollRect = scroll.getBoundingClientRect();
  const target = scroll.scrollLeft + cellRect.left - scrollRect.left - (scroll.clientWidth - cellRect.width) / 2;
  scroll.scrollLeft = Math.max(0, Math.min(target, scroll.scrollWidth - scroll.clientWidth));
  const rect = cell.getBoundingClientRect();
  if (rect.top < 0 || rect.bottom > window.innerHeight) cell.scrollIntoView({ block: 'nearest', inline: 'nearest' });
}

async function runExclusive(key, trigger, operation) {
  if (busyActions.has(key)) return;
  busyActions.add(key);
  if (trigger) trigger.disabled = true;
  try { return await operation(); }
  finally {
    busyActions.delete(key);
    if (trigger?.isConnected) trigger.disabled = false;
  }
}

async function todoAction(path, message, method = 'POST', trigger = null) {
  return runExclusive(`todo:${method}:${path}`, trigger, async () => {
    try {
      await api(path, { method });
      await loadWorkspace();
      render();
      refreshTodoDialog();
      notify(message);
    } catch (e) { notify(e.message, true); }
  });
}

function taskFilters() {
  return state.route === 'calendar' && state.taskView === 'directory' ? state.directoryTaskFilters
    : {query:state.taskQuery,priority:state.taskPriority,filter:state.filter};
}
function setTaskFilters(values) {
  if (state.route === 'calendar' && state.taskView === 'directory') Object.assign(state.directoryTaskFilters,values);
  else for (const [key,value] of Object.entries(values)) state[{query:'taskQuery',priority:'taskPriority',filter:'filter'}[key]] = value;
}
function taskListView(tasks) {
  const filters = taskFilters(), pinned = state.db.pins?.[user().id] || [];
  const useServerSearch = taskSearchActive();
  let filtered, totalCount, pagerHtml = '', statusHint = '';
  let loading = false, failed = false;
  if (useServerSearch) {
    const search = state.taskSearch.key === taskSearchParams().toString() ? state.taskSearch : null;
    filtered = search?.items || [];
    totalCount = search?.total ?? filtered.length;
    loading = !search || search.loading;
    failed = Boolean(search?.error);
    if (loading && !filtered.length) statusHint = '<p class="panel-note" role="status">正在加载任务…</p>';
    else if (failed) statusHint = `<p class="panel-note" role="alert">${esc(search.error)} ${button('重试', 'task-search-retry', '', 'text-button')}</p>`;
    if (search?.totalPages > 1) {
      pagerHtml = `<div class="crm-pager-bar"><span class="crm-pager-info">第 ${search.page} / ${search.totalPages} 页 · 共 ${totalCount} 项</span><div class="crm-pager-btns">${button('上一页', 'task-page-prev', '', 'soft-button')}${button('下一页', 'task-page-next', '', 'soft-button')}</div></div>`;
    }
  } else {
    const base = tasks ?? visibleTasks(state.db, user()).filter(t => t.owners.includes(user().id));
    const query = filters.query.trim().toLocaleLowerCase();
    filtered = base.filter(t => filters.filter === 'focus' ? pinned.includes(t.id) : filters.filter === 'unfinished' ? t.status !== 'done' : filters.filter === 'all' || t.status === filters.filter)
      .filter(t => !filters.priority || t.priority === filters.priority)
      .filter(t => taskMatchesQuery(t, query));
    totalCount = filtered.length;
  }
  const active = Boolean(filters.query || filters.priority || filters.filter !== 'all');
  const statusFilters = `<div class="segmented task-status-filters" role="group" aria-label="任务状态">${[['all', '全部'], ['unfinished', '未完成'], ['focus', '个人重点'], ...Object.entries(STATUS)].map(([id, label]) => `<button class="segment ${filters.filter === id ? 'is-active' : ''}" aria-pressed="${filters.filter === id}" data-filter="${id}">${label}</button>`).join('')}</div>`;
  const searchForm = `<form class="task-search" data-form="task-filter" role="search"><label class="search-field"><span aria-hidden="true">⌕</span><input type="search" name="query" data-task-query value="${esc(filters.query)}" placeholder="任务、说明或负责人" aria-label="搜索任务" autocomplete="off"></label><select name="priority" data-task-select aria-label="筛选优先级"><option value="">全部优先级</option>${Object.entries(PRIORITY).map(([value, label]) => `<option value="${value}" ${filters.priority === value ? 'selected' : ''}>${label}</option>`).join('')}</select>${active ? button('重置', 'clear-task-search', '', 'text-button task-reset') : ''}</form>`;
  const table = taskTable(filtered);
  return `<div class="task-filter-bar"><div class="task-filter-head">${statusFilters}<span class="filter-count" role="status" title="共 ${totalCount} 项任务">${totalCount}</span></div>${searchForm}</div>` + statusHint + (filtered.length ? table + pagerHtml + '<p class="task-live-empty" hidden>没有匹配的任务，换个关键词试试</p>' : (loading || failed ? '' : empty('当前筛选没有任务')));
}

function taskTable(tasks) {
  return `<p class="task-table-hint">左右滑动查看负责人和截止时间</p><section class="task-table-panel" aria-label="任务表格"><table class="task-table"><thead><tr><th scope="col">任务名称</th><th scope="col">状态 / 优先级</th><th scope="col">负责人</th><th scope="col">起止时间</th></tr></thead><tbody>${tasks.map(t => `<tr tabindex="0" data-action="task-row" data-id="${esc(t.id)}" aria-label="打开任务：${esc(t.title)}" class="${t.status === 'done' ? 'is-done' : ''}"><td><button class="task-title-button" data-action="task" data-id="${esc(t.id)}"><span class="task-tag-dot" style="background:${taskPalette(t).bg}" title="${esc(taskTag(t)?.name || '长期任务')}"></span>${esc(t.title)}</button>${tagBadge(t)}<small>${esc(t.detail)}</small></td><td><div class="task-table-pills">${statusPill(t.status)}${priorityPill(t.priority)}</div></td><td>${esc(names(t.owners))}</td><td class="due ${isOverdue(t) ? 'due--late' : ''}">${dueText(taskStartAt(t))}<br>${dueText(t.dueAt)}</td></tr>`).join('')}</tbody></table></section>`;
}

function resetLogFilters() {
  for (const key of ['logQuery','logFrom','logTo']) state[key] = '';
}
function readLogFilters(form) {
  const values = Object.fromEntries(new FormData(form));
  for (const [name,key] of Object.entries({query:'logQuery',from:'logFrom',to:'logTo'})) state[key] = values[name] || '';
  if (state.logFrom || state.logTo) state.logRange = 'all';
  if (state.logFrom && state.logTo && state.logFrom > state.logTo) { [state.logFrom,state.logTo] = [state.logTo,state.logFrom]; }
}
function logsPage() {
  const from = state.logFrom || (state.logRange === '7' ? dayOffset(-6) : state.logRange === '30' ? dayOffset(-29) : '');
  const to = state.logTo || dateKey(), query = state.logQuery.trim().toLowerCase();
  const result = currentLogSearch();
  const logs = state.db.logSearchApi ? (result?.items || []) : visibleLogs(state.db,user()).filter(l => l.author === user().id && (!from || l.date >= from) && l.date <= to)
    .filter(l => !query || `${l.title} ${l.content}`.toLowerCase().includes(query))
    .sort((a,b) => b.date.localeCompare(a.date) || String(b.updatedAt || '').localeCompare(String(a.updatedAt || '')));
  const needsHistory = state.logRange !== '7';
  const loading = state.db.logSearchApi ? !result || result.loading : needsHistory && state.logLoading;
  const error = state.db.logSearchApi ? result?.error : needsHistory && state.logError;
  const active = query || state.logFrom || state.logTo;
  return head('我的日志', '记录今日完成、下一步计划，以及需要协助的问题。其他成员日志可在公司通讯录中按权限查看。', button('写日志','new-log','','primary-button')) +
    `<section class="log-filter" aria-busy="${loading}"><div class="segmented log-range" role="group" aria-label="日志时间范围">${[['7','近7天'],['30','近30天'],['all','全部']].map(([id,label]) => `<button class="segment ${state.logRange === id ? 'is-active' : ''}" aria-pressed="${state.logRange === id}" data-log-range="${id}">${label}</button>`).join('')}</div><form class="log-search log-discovery" data-form="log-filter"><label class="search-field"><span aria-hidden="true">⌕</span><input type="search" name="query" value="${esc(state.logQuery)}" placeholder="搜索日志标题或工作内容" aria-label="搜索日志"></label><div class="log-filter-fields"><label>日志开始日期<input name="from" type="date" data-log-select max="${dateKey()}" value="${state.logFrom}"></label><label>日志结束日期<input name="to" type="date" data-log-select max="${dateKey()}" value="${state.logTo}"></label></div></form><div class="log-filter-summary"><span role="status">${loading ? '正在加载历史日志…' : error ? esc(error) : state.db.logSearchApi ? `已显示 ${logs.length} 篇日志` : `共 ${logs.length} 篇日志`}</span>${error ? button('重新加载','retry-log-history','','text-button') : ''}${active ? button('清除筛选','clear-log-filters','','text-button') : ''}</div></section><section class="log-results" aria-label="日志列表">${logs.map(logCard).join('') || empty(loading ? '正在加载日志' : error ? '日志加载失败，请重试' : '这个范围内没有符合条件的日志')}</section>`;
}

const messageKey = r => r.messageType === 'update' ? r.id : `${r.id}:${r.status}:${r.reviewedAt || r.createdAt}:${(r.reviews || []).map(v => `${v.reviewer}:${v.approve}`).join(',')}`;
function allMessages() {
  return [...visibleRequests(state.db,user()), ...(state.db.notifications || []).map(n => ({...n,messageType:'update'}))];
}
function readMessages() {
  try { const value = JSON.parse(localStorage.getItem(`pandora.messages.${user().id}`) || '[]'); return Array.isArray(value) ? value : []; } catch { return []; }
}
function isMessageRead(r, readSet) {
  if (r.messageType === 'update' && state.db?.notificationReadApi && r.readAt) return true;
  return readSet.has(messageKey(r));
}
function unreadMessages() {
  const read = new Set(readMessages());
  return allMessages().filter(r => !isMessageRead(r, read)).length;
}
function markMessagesRead(requests, markAll = false) {
  try { localStorage.setItem(`pandora.messages.${user().id}`, JSON.stringify([...new Set([...readMessages(), ...requests.map(messageKey)])].slice(-2000))); } catch { /* Storage may be unavailable in private browsing. */ }
  if (!state.db?.notificationReadApi || !state.token) return;
  if (markAll) {
    const nowIso = new Date().toISOString();
    (state.db.notifications || []).forEach(n => { if (!n.readAt) n.readAt = nowIso; });
    void api('/notifications/read', { method: 'POST', body: JSON.stringify({ all: true }) }).catch(() => {});
    return;
  }
  const ids = requests.filter(r => r.messageType === 'update' && r.id && !r.readAt).map(r => r.id);
  if (ids.length) {
    const nowIso = new Date().toISOString();
    const idSet = new Set(ids);
    (state.db.notifications || []).forEach(n => { if (idSet.has(n.id) && !n.readAt) n.readAt = nowIso; });
    void api('/notifications/read', { method: 'POST', body: JSON.stringify({ ids }) }).catch(() => {});
  }
}
function updateMessageCard(n) {
  const label = {tasks:'任务看板更新', 'contract-expiry':'合同到期提醒', 'membership-expiry':'会员到期提醒'}[n.kind] || '事件纪更新';
  return `<article class="log-card"><div class="log-card-top"><b>${label}</b><span>${stamp(n.createdAt)}</span></div><h3>${esc(n.title)}</h3><p>${esc(n.summary)}</p>${button('查看消息','notification',n.id,'soft-button')}</article>`;
}
function messagesContent() {
  const read = new Set(readMessages()), all = allMessages();
  const requests = all.filter(r => state.messageFilter === 'review' ? canReviewRequest(user(),r) : state.messageFilter === 'mine' ? r.proposer === user().id : state.messageFilter === 'results' ? r.messageType !== 'update' && r.status !== 'pending' : state.messageFilter === 'unread' ? !isMessageRead(r, read) : ['events','tasks','contract-expiry','membership-expiry'].includes(state.messageFilter) ? r.messageType === 'update' && r.kind === state.messageFilter : true)
    .sort((a,b) => Number(canReviewRequest(user(),b)) - Number(canReviewRequest(user(),a)) || String(b.reviewedAt || b.createdAt).localeCompare(String(a.reviewedAt || a.createdAt)));
  return `<div class="messages-toolbar"><p>业务提醒、工作更新与申请审核通知</p>${button('全部已读','messages-read','','soft-button')}</div>` +
    `<section class="message-summary"><span><b>${all.filter(r => canReviewRequest(user(),r)).length}</b>待我审核</span><span><b>${all.filter(r => r.proposer === user().id && r.status === 'pending').length}</b>我的待审申请</span><span><b>${unreadMessages()}</b>未读消息</span></section><div class="segmented message-filters">${[['all','全部'],['unread','未读'],['events','事件纪'],['tasks','任务看板'],['review','待我审核'],['mine','我的申请'],['results','审核结果'],...(all.some(r => r.kind === 'contract-expiry') ? [['contract-expiry','合同提醒']] : []),...(all.some(r => r.kind === 'membership-expiry') ? [['membership-expiry','会员提醒']] : [])].map(([id,label]) => `<button class="segment ${state.messageFilter === id ? 'is-active' : ''}" data-message-filter="${id}">${label}</button>`).join('')}</div><section class="message-list">${requests.map(r => `<div class="message-item ${isMessageRead(r, read) ? '' : 'is-unread'}">${r.messageType === 'update' ? updateMessageCard(r) : requestCard(r)}</div>`).join('') || empty('暂无此类消息')}</section>`;
}
function openMessages() {
  open('消息', `<div class="messages-dialog">${messagesContent()}</div>`);
  modal.dataset.messages = 'list';
}

function notificationDetail(id) {
  const n = (state.db.notifications || []).find(n => n.id === id);
  if (!n) return;
  markMessagesRead([{...n,messageType:'update'}]); render();
  const task = visibleTasks(state.db,user()).find(t => t.id === n.targetId);
  const highlight = (state.db.highlights || []).find(h => h.id === n.targetId);
  open(n.title, `<div class="request-content">${button('‹ 返回消息','messages-return','','text-button messages-back')}<p>${esc(n.summary)}</p><p class="panel-note">${stamp(n.createdAt)}</p>${task ? button('查看任务','task',task.id,'soft-button') : highlight ? button('查看事项','highlight',highlight.id,'soft-button') : n.kind === 'contract-expiry' ? '<p class="panel-note">请前往 Web 管理端「人事与账号」查看 30 天内到期合同并办理续签。</p>' : n.kind === 'membership-expiry' ? (crm.allowed() && n.targetId ? button('查看客户档案','crm-open-customer',n.targetId,'soft-button') : '<p class="panel-note">请使用已授权的手机 App 打开「客户管理」并筛选 30 天内到期会员跟进续费。</p>') : '<p class="panel-note">该内容已移除或当前不在你的查看范围内。</p>'}</div>`);
  modal.dataset.messages = 'detail';
}


const lunarFormatter = new Intl.DateTimeFormat('zh-CN-u-ca-chinese', {year:'numeric', month:'long', day:'numeric'});
function lunarDate(day) {
  const parts = lunarFormatter.formatToParts(new Date(`${day}T12:00:00`));
  const part = type => parts.find(p => p.type === type)?.value || '';
  const n = Number(part('day'));
  const digits = ['一','二','三','四','五','六','七','八','九','十'];
  const label = n <= 10 ? `初${digits[n-1]}` : n < 20 ? `十${digits[n-11]}` : n === 20 ? '二十' : n < 30 ? `廿${digits[n-21]}` : '三十';
  return {short:n === 1 ? part('month') : label, full:`${part('yearName')}年${part('month')}${label}`};
}
// Holiday and solar-term metadata is loaded from the backend per calendar year.

function dayMarkers(day) {
  const markers = [];
  const metadata = state.calendarMetadata.years[day.slice(0,4)]?.data;
  const holiday = metadata?.holidays[day];
  if (holiday) {
    markers.push({ type: holiday.type === 'holiday' ? 'rest' : 'work', label: holiday.type === 'holiday' ? '休' : '班' });
    markers.push({ type: 'event', label: holiday.label });
  }
  const term = metadata?.solarTerms[day];
  if (term && !holiday) {
    markers.push({ type: 'event', label: term });
  }
  const lunar = lunarDate(day);
  if (!markers.some(m => m.type === 'event')) {
    markers.push({ type: 'lunar', label: lunar.short });
  }
  return markers;
}
const plusIcon = '<svg viewBox="0 0 24 24" width="24" height="24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3v18"/><path d="M3 12h18"/></svg>';
const monthName = date => ['一','二','三','四','五','六','七','八','九','十','十一','十二'][date.getMonth()] + '月';
const WEEKDAY = ['周日','周一','周二','周三','周四','周五','周六'];
// 公司页的日历、任务列表、通讯录与客户管理共用统一顶部导航。
const crm = createMobileCrm({api,apiBase:API,token:()=>state.token,user,open,refresh:refreshView,notify,button,esc,dateKey});
const viewSwitch = active => {
  const items = [['calendar','日历'],['list','任务列表'],['directory','通讯录'],...(crm.allowed()?[['crm','客户管理']]:[])];
  return `<div class="view-switch ${items.length === 4 ? 'view-switch--4' : ''}" role="tablist" aria-label="视图切换">${items.map(([id,label]) => `<button class="view-switch-item ${active === id ? 'is-active' : ''}" role="tab" aria-selected="${active === id}" data-task-view="${id}">${label}</button>`).join('')}</div>`;
};
function calendarAgenda(tasks, logs, todos = []) {
  const dayTasks = tasks.filter(t => taskOccursOn(t,state.calendarDate)).sort((a,b) => a.dueAt.localeCompare(b.dueAt) || a.id.localeCompare(b.id));
  const dayLogs = logs.filter(l => l.date === state.calendarDate);
  const dayTodos = todos.filter(t => t.date === state.calendarDate).sort((a, b) => Number(a.done) - Number(b.done));
  const date = new Date(`${state.calendarDate}T12:00:00`);
  const layout = taskDayLayout(dayTasks,state.calendarDate);
  const columns = Math.max(1,...layout.map(item => item.columns));
  const time = minute => `${String(Math.floor(minute/60)).padStart(2,'0')}:${String(minute%60).padStart(2,'0')}`;
  const event = ({task:t,start,end,lane,columns}) => `<div style="${taskColorStyle(t)};--start:${start};--duration:${Math.min(1440-start,Math.max(36,end-start))};--lane:${lane};--columns:${columns}" class="timed-task event--${t.priority} ${t.status === 'done' ? 'event--done' : ''}"><button style="${taskColorStyle(t)}" class="timeline-item event--${t.priority} ${t.status === 'done' ? 'event--done' : ''}" data-start-minute="${start}" data-action="task" data-id="${esc(t.id)}" aria-label="${esc(t.title)} ${time(start)} 至 ${time(end)} ${STATUS[t.status]}"><span class="timeline-copy"><b>${esc(t.title)}</b><small>${time(start)}–${time(end)} · ${STATUS[t.status]}</small><small>${esc(names(t.owners))}</small>${taskStartAt(t).slice(0,10) !== t.dueAt.slice(0,10) ? `<small>跨天 · ${taskPeriodText(t)}</small>` : ''}</span></button></div>`;
  const hours = Array.from({length:24}, (_,hour) => `<div class="calendar-hour" data-hour="${hour}"><span class="hour-label">${String(hour).padStart(2,'0')}:00</span><div class="hour-events">${layout.filter(t => Math.floor(t.start/60) === hour).map(event).join('')}</div></div>`).join('');
  const allDay = dayLogs.length || dayTodos.length ? `<div class="timeline-all-day"><span class="all-day-label">事项与日志</span><div>${dayTodos.map(t=>`<button style="${todoColorStyle(t)}" class="timeline-item event--todo ${t.done?'event--done':''}" data-action="todo-select" data-id="${state.calendarDate}"><span class="timeline-copy"><b>${esc(t.title)}</b><small>每日事项 · ${t.done?'已完成':'待完成'}</small></span></button>`).join('')}${dayLogs.map(l => `<button class="timeline-item event--log" data-action="log" data-id="${esc(l.id)}"><span class="timeline-copy"><b>${esc(l.title)}</b><small>工作日志${isDemoLog(l) ? ' · 演示记录' : ''}</small></span></button>`).join('')}</div></div>` : '';
  let historyNote = '';
  if (state.calendarDate < dayOffset(-6)) {
    if (state.db?.logSearchApi) {
      const dates = calendarDates('week', state.calendarDate);
      const weekKey = `${dates[0]}:${dates.at(-1)}`;
      const weekLoading = Boolean(state.calendarLogs.loading[weekKey]);
      const weekError = state.calendarLogs.errors[weekKey];
      const weekLoaded = Boolean(state.calendarLogs.weeks[weekKey]);
      if (!weekLoaded) {
        historyNote = `<p class="calendar-history-note" role="status">${weekLoading ? '正在加载历史日志…' : '历史日志尚未加载完整'} ${weekError ? button('重试','retry-log-history','','text-button') : ''}</p>`;
      }
    } else if (!state.logHistoryLoaded) {
      historyNote = `<p class="calendar-history-note" role="status">${state.logLoading ? '正在加载历史日志…' : '历史日志尚未加载完整'} ${state.logError ? button('重试','retry-log-history','','text-button') : ''}</p>`;
    }
  }
  return `<section class="calendar-day-timeline calendar-hour-timeline" aria-label="${state.calendarDate} 任务与日志时间线"><header class="timeline-header"><h2>${date.getFullYear()}年${date.getMonth()+1}月${date.getDate()}日 − ${WEEKDAY[date.getDay()]}</h2><p>${lunarDate(state.calendarDate).full}</p></header>${historyNote}${allDay}${columns > 2 ? '<p class="calendar-history-note">同一时段有多项任务，可左右滑动查看。</p>' : ''}<div class="timeline-list timed-agenda" style="--agenda-width:${Math.min(columns, 6) * 140 + 58}px">${hours}</div></section>`;
}
function calendarMonthRows(tasks, dates, selectedDate = state.calendarDate, directory = false) {
  const weeks = [];
  const month = selectedDate.slice(0,7);
  const summary = !directory && state.db?.calendarMonthSummaryApi ? state.calendarMonthSummaries.months[month] : null;
  const layouts = summary
    ? calendarMonthLayoutFromSummary(summary.days, dates, month, 3)
    : calendarMonthLayout(tasks, dates, month);
  for (let i = 0; i < dates.length; i += 7) {
    const days = dates.slice(i, i + 7);
    if (!days.some(day => day.slice(0,7) === month)) continue;
    const layout = layouts[i / 7];
    const items = layout.dates.map(({ day, overflow }, column) => {
      if (day.slice(0,7) !== month) return '';
      return `<div class="month-day-events" data-event-day="${day}" style="grid-column:${column + 1}">${overflow ? `<button class="calendar-more" style="grid-column:${column + 1};grid-row:${layout.laneCount + 1}" data-action="${directory ? 'directory-day' : 'calendar-overflow'}" data-id="${day}" aria-label="查看 ${day} 其余 ${overflow} 项任务">+${overflow}</button>` : ''}</div>`;
    }).join('');
    const spans = layout.segments.map(({ task: t, lane, column, length, start, end }) => {
      const continuation = `${taskStartAt(t).slice(0,10) < start ? ' continues-before' : ''}${t.dueAt.slice(0,10) > end ? ' continues-after' : ''}`;
      return `<button class="month-task-span zoom-event${continuation}" style="${taskColorStyle(t)};grid-column:${column + 1} / span ${length};grid-row:${lane + 1}" data-span-start="${start}" data-span-end="${end}" data-lane="${lane}" data-action="task" data-id="${esc(t.id)}" title="${esc(t.title)}" aria-label="${esc(t.title)}，${start} 至 ${end}"><span class="zoom-event-text">${esc(t.title)}</span></button>`;
    }).join('');
    weeks.push(`<div class="calendar-week-row zoom-level-2${layout.laneCount ? ' has-events' : ''}"><div class="calendar-week-dates">${days.map(day => calendarDateCell(day,selectedDate,directory)).join('')}</div><div class="month-events-grid">${spans}${items}</div></div>`);
  }
  return weeks.join('');
}
function calendarDateCell(day, selectedDate = state.calendarDate, directory = false) {
  const outside = (directory || state.calendarMode === 'month') && day.slice(0,7) !== selectedDate.slice(0,7);
  if (outside) {
    // 非当月日期渲染为空单元格，保持 7 列网格对齐
    return `<article class="calendar-day is-outside"></article>`;
  }
  const markers = dayMarkers(day);
  const restWork = markers.find(m => m.type === 'rest' || m.type === 'work');
  const subLabel = markers.find(m => m.type === 'event' || m.type === 'lunar');
  const isWeekend = [0,6].includes(new Date(`${day}T12:00:00`).getDay());
  return `<article class="calendar-day ${day===dateKey()?'is-today':''} ${day===selectedDate?'is-selected':''} ${isWeekend?'is-weekend':''}">
    <button class="day-date" ${directory ? `data-action="directory-day" data-id="${day}"` : `data-day="${day}"`} aria-pressed="${day===selectedDate}" ${day===dateKey()?'aria-current="date"':''} aria-label="查看 ${day} 日安排">
      <span class="day-number">${Number(day.slice(-2))}</span>
      <small class="day-sub ${restWork ? `day-sub--${restWork.type}` : ''}">
        ${restWork ? `<em>${restWork.label}</em>` : ''}${subLabel ? esc(subLabel.label) : ''}
      </small>
    </button>
  </article>`;
}
const taskPeriodText = t => `${dueText(taskStartAt(t))} — ${dueText(t.dueAt)}`;
function calendarSelectedAgenda(tasks, todos = []) {
  const month = state.calendarDate.slice(0, 7);
  const summary = state.db?.calendarMonthSummaryApi ? state.calendarMonthSummaries.months[month] : null;
  const daySummary = summary?.days?.[state.calendarDate];
  const list = daySummary
    ? (daySummary.items || [])
    : tasks.filter(t=>taskOccursOn(t,state.calendarDate)).sort((a,b)=>taskStartAt(a).localeCompare(taskStartAt(b))||a.id.localeCompare(b.id));
  const totalDayCount = daySummary ? (daySummary.count ?? list.length) : list.length;
  const dayTodos = todos.filter(t => t.date === state.calendarDate).sort((a, b) => Number(a.done) - Number(b.done));
  const doneCount = dayTodos.filter(t => t.done).length;
  const todoBlock = dayTodos.length ? `<div class="agenda-todos"><div class="agenda-todos-head"><b>每日事项</b><span>${doneCount}/${dayTodos.length} 已完成</span></div>${dayTodos.map(t=>`<button style="${todoColorStyle(t)}" class="agenda-todo ${t.done?'is-done':''}" data-action="todo-select" data-id="${state.calendarDate}"><span class="todo-check">${t.done?'✓':''}</span><span>${esc(t.title)}</span></button>`).join('')}</div>` : '';
  return `<section class="calendar-selected-agenda" aria-label="所选日期的任务"><header><div><h2>${shortDate(state.calendarDate)}的任务</h2><p>${totalDayCount} 项安排 · 包含当天持续进行的任务</p></div><button data-mode="week">查看当天安排 ›</button></header>${list.slice(0,3).map(t=>`<button class="calendar-selected-task" style="${taskColorStyle(t)}" data-action="task" data-id="${esc(t.id)}"><span class="selected-task-dot selected-task-dot--${t.priority}"></span><span><b>${esc(t.title)}</b><small>${taskPeriodText(t)}</small><small>${esc(names(t.owners))} · ${STATUS[t.status]}</small></span></button>`).join('')||'<p class="calendar-selected-empty">当天没有任务安排</p>'}${totalDayCount > 3 ? button(`+${totalDayCount-3}`, 'calendar-overflow', state.calendarDate, 'calendar-more') : ''}${todoBlock}</section>`;
}
function crmPage() {
  if (!crm.allowed()) {
    state.taskView = state.prevTaskView || 'calendar';
    return calendarPage();
  }
  return `<div class="company-panel crm-page"><section class="task-page-head"><div class="task-page-title"><span class="eyebrow">公司 · 客户管理</span><h1>客户管理</h1></div></section><div class="task-view-row">${viewSwitch('crm')}</div><div id="crm-root" class="crm-mobile">${crm.markup()}</div></div>`;
}
function calendarPage() {
  if (state.taskView === 'crm') return crmPage();
  if (state.taskView === 'directory') return directoryPage();
  const tasks = currentCalendarTasks();
  const ownLogs = visibleLogs(state.db, user()).filter(l => l.author === user().id);
  const weekDates = state.calendarMode === 'week' ? calendarDates('week', state.calendarDate) : [];
  const weekCachedLogs = state.calendarMode === 'week' && state.db?.logSearchApi
    ? (state.calendarLogs.weeks[`${weekDates[0]}:${weekDates.at(-1)}`]?.items || []).filter(l => l.author === user().id)
    : [];
  const logs = [...new Map([...ownLogs, ...weekCachedLogs].map(l => [l.id, l])).values()];
  // 首页「每日事项」与日历展示同一份数据，日历里也能看到当天事项。
  const todos = state.db.todos || [];
  const date = new Date(`${state.calendarDate}T12:00:00`), month = monthName(date);
  if (state.taskView === 'list') {
    const today = new Date(`${dateKey()}T12:00:00`);
    return `<div class="company-panel"><section class="task-page-head"><div class="task-page-title"><span class="eyebrow">${dateKey()} · ${WEEKDAY[today.getDay()]}</span><h1>我的任务</h1></div>${button('＋ 新建任务','new-task','','primary-button task-create-button')}</section><div class="task-view-row">${viewSwitch('list')}</div>` + taskListView() + `</div>`;
  }
  const isMonth = state.calendarMode === 'month';
  const year = state.calendarDate.slice(0,4), metadata = state.calendarMetadata.years[year]?.data;
  const metadataNote = state.calendarMetadata.errors[year] ? `日历信息暂时无法更新${metadata ? '，使用已缓存数据' : ''} ${button('重试','calendar-metadata-retry','','text-button')}`
    : !metadata ? '正在加载日历信息…' : !metadata.published ? `${year} 年暂未获取到已公布的放假、调休安排，将自动检查更新`
    : metadata.syncStatus === 'unavailable' ? '节假日安排同步暂不可用，使用已缓存数据，将自动重试' : '';
  const zoomClass = isMonth ? 'zoom-2' : '';
  const top = `<header class="ios-calendar-toolbar"><div class="calendar-title-group"><h1 class="ios-month-title"><button data-action="calendar-back" aria-label="选择日期" title="点击选择年份、月份或日期"><span>${month}</span><small>选择日期</small></button></h1><span class="calendar-year">${date.getFullYear()}年</span></div><div class="calendar-head-actions"><button class="calendar-today-button" data-action="today">今天</button><button class="calendar-create-button" data-action="new-task" aria-label="新建任务">${plusIcon}</button></div></header><div class="calendar-view-row">${viewSwitch('calendar')}</div>`;
  const dates = calendarDates(isMonth ? 'month' : 'week', state.calendarDate);
  const dateStrip = `<section class="calendar-panel calendar-panel--${isMonth?'month':'week'}" aria-label="${date.getFullYear()}年${date.getMonth()+1}月"><div class="calendar-week">${['日','一','二','三','四','五','六'].map(v=>`<span>${v}</span>`).join('')}</div><div class="calendar-grid" style="--calendar-rows:${dates.length/7}">${isMonth ? calendarMonthRows(tasks,dates) : dates.map(day=>calendarDateCell(day)).join('')}</div></section>`;
  const weekNavigation = isMonth ? '' : `<div class="calendar-week-navigation" role="group" aria-label="切换周"><button data-action="calendar-week-prev" aria-label="上一周" title="上一周">‹</button><span>${shortDate(dates[0])} — ${shortDate(dates[6])}</span><button data-action="calendar-week-next" aria-label="下一周" title="下一周">›</button></div>`;
  const modes = `<div class="calendar-mode-tabs" role="group" aria-label="日历周期">${[['month','月'],['week','周']].map(([mode,label]) => `<button data-mode="${mode}" aria-pressed="${state.calendarMode === mode}">${label}</button>`).join('')}</div>`;
  return `<section class="ios-calendar ios-calendar--${state.calendarMode} ${zoomClass}">${top}${modes}${metadataNote ? `<p class="calendar-metadata-note" role="status">${metadataNote}</p>` : ''}${isMonth?`<div class="calendar-month-content" id="calendar-scroll-area">${dateStrip}${calendarSelectedAgenda(tasks,todos)}</div>`:weekNavigation+dateStrip+`<div class="calendar-agenda-scroll">${calendarAgenda(tasks,logs,todos)}</div>`}</section>`;
}

async function loadDirectory() {
  if (state.directoryLoading) return;
  const token = state.token;
  state.directoryLoading = true; state.directoryError = '';
  try {
    const contacts = await api('/directory');
    if (state.token !== token) return;
    if (!Array.isArray(contacts)) throw new Error('通讯录数据无效');
    state.directoryContacts = Object.fromEntries(contacts.map(contact => [contact.id,contact]));
  } catch (error) { if (state.token === token) state.directoryError = error.message; }
  finally {
    if (state.token === token) {
      state.directoryLoading = false;
      if (state.route === 'calendar' && state.taskView === 'directory') refreshView();
    }
  }
}

function directoryPage() {
  const members = USERS.filter(u => u.enabled !== false).map(u => {
    const contact = state.directoryContacts[u.id];
    return contact ? {...u, phone:contact.phone ?? u.phone, avatarData:contact.avatarData, avatarUrl:contact.avatarUrl ?? u.avatarUrl, hasAvatar:contact.hasAvatar ?? u.hasAvatar} : u;
  });
  const member = members.find(u => u.id === state.directoryMember);
  const top = `<section class="task-page-head"><div class="task-page-title"><span class="eyebrow">公司 · ${members.length} 位成员</span><h1>企业通讯录</h1></div></section><div class="task-view-row">${viewSwitch('directory')}</div>${state.directoryLoading ? '<p class="panel-note" role="status">正在加载联系人…</p>' : state.directoryError ? `<p role="alert">联系人加载失败 ${button('重试','directory-reload','','text-button')}</p>` : ''}`;
  if (!member) {
    const query = state.directoryQuery.trim().toLocaleLowerCase();
    const filtered = members.filter(u => `${u.name} ${u.department} ${u.roleName || u.role} ${u.phone || ''}`.toLocaleLowerCase().includes(query));
    const departments = [...new Set(filtered.map(u => u.department || '未分配部门'))].sort(organizationDepartmentOrder);
    const tree = departments.map(department => {
      const people = filtered.filter(u => (u.department || '未分配部门') === department).sort(organizationMemberOrder);
      const roles = [...new Set(people.map(u => u.roleName || u.role))];
      return `<details class="directory-department" open><summary><span class="directory-branch" aria-hidden="true">▾</span><b>${esc(department)}</b><span>${people.length} 人</span></summary><div class="directory-roles">${roles.map(role => `<details class="directory-role" open><summary>${esc(role)}<span>${people.filter(u => (u.roleName || u.role) === role).length}</span></summary><div>${people.filter(u => (u.roleName || u.role) === role).map(u => `<button class="directory-person" data-action="directory-member" data-id="${esc(u.id)}">${person(u)}<span aria-hidden="true">›</span></button>`).join('')}</div></details>`).join('')}</div></details>`;
    }).join('');
    return `<div class="company-panel directory-page">${top}<form class="directory-search" data-form="directory-search" role="search"><label class="search-field"><span aria-hidden="true">⌕</span><input type="search" name="query" data-directory-query aria-label="搜索通讯录" placeholder="搜索姓名、部门、岗位或手机号" value="${esc(state.directoryQuery)}"></label><button class="soft-button" type="submit">搜索</button></form><section class="directory-tree" aria-label="公司组织结构"><header><span class="directory-company-mark">P</span><div><h2>公司成员</h2><p>按部门与岗位查看</p></div><span>${filtered.length} 人</span></header>${tree || empty('没有匹配的成员')}</section></div>`;
  }
  const remoteTasks = state.directoryTab === 'month' ? Boolean(directoryMonthOwner()) : taskSearchActive();
  const tasks = remoteTasks ? null : visibleTasks(state.db,user()).filter(t => t.owners.includes(member.id));
  const result = state.directoryTab === 'logs' ? currentLogSearch() : null;
  const logs = state.db.logSearchApi ? result?.items || [] : visibleLogs(state.db,user()).filter(l => l.author === member.id).sort((a,b) => b.date.localeCompare(a.date));
  const canTasks = canSeeUser(user(),member.id);
  const canLogs = canViewLog(user(),member.id);
  const tabs = `<div class="segmented directory-tabs" role="group" aria-label="成员工作信息">${[['tasks','任务清单'],['month','任务月视图'],['logs','工作日志']].map(([id,label]) => `<button data-action="directory-tab" data-id="${id}" class="segment ${state.directoryTab === id ? 'is-active' : ''}" aria-pressed="${state.directoryTab === id}">${label}</button>`).join('')}</div>`;
  let content;
  if (state.directoryTab === 'logs') {
    const loading = state.db.logSearchApi ? !result || result.loading : state.logLoading;
    const error = state.db.logSearchApi ? result?.error : state.logError;
    content = !canLogs ? empty('该成员日志不在你的查看范围内') : `<div class="directory-log-status">${loading ? '<p class="panel-note" role="status">正在加载历史日志…</p>' : error ? `<p role="alert">${esc(error)} ${button('重试','directory-retry','','text-button')}</p>` : ''}</div><section class="log-results">${logs.map(logCard).join('') || (!loading && !error ? empty('该成员暂无日志') : '')}${moreLogsButton(result)}</section>`;
  }
  else if (!canTasks) content = empty('该成员任务不在你的查看范围内');
  else if (state.directoryTab === 'month') content = directoryMonth(tasks);
  else content = (tasks ? `<div class="directory-task-summary"><b>任务清单</b><span>${tasks.length} 项 · ${tasks.filter(t => t.status !== 'done').length} 项未完成</span></div>` : '') + taskListView(tasks);
  return `<div class="company-panel directory-page">${top}${button('‹ 返回通讯录','directory-back','','text-button directory-back')}<section class="directory-profile">${avatar(member,`avatar avatar--${esc(member.color || 'green')}`)}<div><h2>${esc(member.name)}</h2><p>${esc(member.department || '未设置部门')} · ${esc(member.roleName || member.role)}</p><span>手机号 · ${esc(member.phone || '未填写')}</span></div></section>${tabs}${content}</div>`;
}

function directoryMonth(tasks) {
  const date = state.directoryDate;
  const dates = calendarDates('month',date);
  let status = '';
  if (tasks === null) {
    const owner = directoryMonthOwner();
    const range = calendarTaskRange('month', date, owner);
    const cache = state.calendarTasks;
    tasks = cache.ranges[range.key]?.tasks || [];
    const error = cache.errors[range.key];
    if (error) status = `<p class="panel-note" role="alert">${esc(error)} ${button('重试','directory-month-retry','','text-button')}</p>`;
    else if (!cache.ranges[range.key]) status = '<p class="panel-note" role="status">正在加载任务…</p>';
  }
  const list = tasks.filter(t => taskOccursOn(t,date));
  return `<section class="directory-month ios-calendar ios-calendar--month zoom-2"><header class="directory-month-head"><button class="directory-month-select" data-action="directory-jump" aria-label="选择任务日期"><b>${date.slice(0,4)} 年 ${Number(date.slice(5,7))} 月</b><small>选择日期</small></button><button class="directory-today" data-action="directory-today" title="回到今天，查看当天任务" aria-label="回到今天，查看当天任务"><span>回到今天</span><small>${shortDate(dateKey())}</small></button></header><section class="calendar-panel calendar-panel--month"><div class="calendar-week">${['日','一','二','三','四','五','六'].map(w => `<span>${w}</span>`).join('')}</div><div class="calendar-grid">${calendarMonthRows(tasks,dates,date,true)}</div></section>${status || `<section class="directory-day-tasks"><h3>${shortDate(date)} · ${list.length} 项任务</h3>${list.map(taskCard).join('') || '<p class="panel-note">当天没有任务安排</p>'}</section>`}</section>`;
}

async function directoryAction(name,id) {
  if (name === 'directory-reload') return loadDirectory();
  if (name === 'directory-month-retry') return loadCalendarTasks(true);
  if (name === 'directory-member') { state.directoryMember=id; state.directoryTaskFilters={query:'',priority:'',filter:'all'}; state.directoryTab='tasks'; state.directoryDate=dateKey(); }
  if (name === 'directory-back') state.directoryMember='';
  if (name === 'directory-tab') state.directoryTab=id;
  if (name === 'directory-day') state.directoryDate=id;
  if (name === 'directory-today') state.directoryDate=dateKey();
  if (name === 'directory-jump') return pickDate({value:state.directoryDate,title:'选择任务月份',onSelect(value){state.directoryDate=value;render(true);void loadCalendarTasks();}});
  render(true);
  if (state.directoryTab === 'month') {
    void loadCalendarMetadata(state.directoryDate.slice(0,4));
    void loadCalendarTasks();
  }
  if (taskSearchActive()) void loadTaskSearch();
  if (state.directoryTab === 'logs' && canViewLog(user(),state.directoryMember)) await loadLogHistory();
}

function highlightsDetail(kind = 'company', id = '') {
  const titles = {company:'事件纪',dispatch:'派发任务'};
  const items = (state.db.highlights || []).filter(h => h.kind === kind && h.enabled !== false && (!id || h.id === id)).sort((a,b) => a.position - b.position);
  const body = `<div class="highlight-dialog-list">${items.map(h => `<article class="announcement"><span class="announcement-tag">第 ${h.position} 项</span><h3>${esc(h.title)}</h3><p class="log-content">${esc(h.content)}</p>${h.taskId ? button('查看关联任务','task',h.taskId,'soft-button') : ''}${kind === 'company' ? (id
    ? '<form class="modal-form" data-form="event-note" data-id="' + esc(id) + '"><label>我的备注 · 仅自己可见<textarea disabled rows="3" maxlength="1000" name="content" placeholder="正在读取…"></textarea></label><button disabled type="submit" class="soft-button">保存备注</button></form>'
    : button('我的备注','highlight',h.id,'soft-button')) : ''}</article>`).join('') || '<p class="detail-copy">暂无展示内容</p>'}</div>`;
  open(id ? items[0]?.title || '重要事项' : titles[kind], body);
  const note = modal.querySelector('[data-form="event-note"]');
  if (note) api('/events/' + encodeURIComponent(id) + '/my-note').then(result => {
    if (!note.isConnected) return;
    note.elements.content.value = result.content || '';
    note.elements.content.placeholder = '写下个人提醒，清空后保存可删除';
    note.elements.content.disabled = note.querySelector('button').disabled = false;
  }).catch(() => { note.elements.content.placeholder = '读取失败，请重新打开事件'; });
}

const kindLabel = k => ({ create: '创建', edit: '编辑', delete: '删除' }[k]);
const requestStatus = {pending:'待审核',approved:'已通过',rejected:'已驳回',withdrawn:'已撤回'};

function requestCard(r) {
  return `<article class="log-card"><div class="log-card-top"><b>${kindLabel(r.kind)}申请</b><span>${requestStatus[r.status]}</span></div><h3>${esc(r.after?.title || r.before?.title)}</h3><p>申请人 · ${esc(userById(r.proposer)?.name)}<br>${stamp(r.createdAt)}</p>${r.proposeReason ? `<p>申请原因：${esc(r.proposeReason)}</p>` : ''}${r.reason ? `<p>审核备注：${esc(r.reason)}</p>` : ''}${r.reviewers?.length ? `<p class="reviewer-progress">审核通过 ${(r.reviews || []).filter(v => v.approve).length} / ${r.reviewers.length} 人</p>` : ''}${button('查看申请', 'request', r.id, 'soft-button')}</article>`;
}

function settingsRow(icon, title, detail, action) {
  return `<button data-action="${action}"><span class="settings-icon" aria-hidden="true">${icon}</span><span><b>${title}</b><small>${detail}</small></span><i aria-hidden="true">›</i></button>`;
}

function minePage() {
  const today = dateKey(), month = today.slice(0, 7);
  const myTasks = visibleTasks(state.db, user()).filter(t => t.owners.includes(user().id));
  const myLogs = visibleLogs(state.db, user()).filter(l => l.author === user().id && !isDemoLog(l));
  const counts = state.db.taskSummary?.counts;
  const pending = counts?.pending ?? myTasks.filter(t => t.status !== 'done').length;
  const done = counts?.doneThisMonth ?? myTasks.filter(t => t.status === 'done' && t.completedAt?.slice(0, 7) === month).length;
  const monthLogs = myLogs.filter(l => l.date.slice(0, 7) === month && l.date <= today).length;
  const days = [0, -1, -2].map(offset => dayOffset(offset));
  const written = days.filter(date => myLogs.some(l => l.date === date)).length;
  return `<div class="mine-page"><section class="profile-hero"><div class="profile-identity"><button class="profile-avatar-button" data-action="change-avatar" aria-label="更换头像">${avatar(user(), `profile-avatar avatar avatar--${esc(user().color || 'blue')}`)}<small>更换</small></button><input id="avatar-file" type="file" accept="image/jpeg,image/png,image/webp" hidden><div><span class="profile-eyebrow">我的工作空间</span><h1>${esc(user().name)}</h1><p>${esc(user().department || '未设置部门')} · ${esc(user().roleName || user().role)}</p><span>手机号 ${esc(user().phone || '未填写')}</span></div></div><div class="profile-bottom"><span>把每天的积累，留在这里</span></div></section>` +
    panel('工作概览', `<dl class="profile-stats"><div><dt>未完成任务</dt><dd>${pending}</dd></div><div><dt>本月已完成</dt><dd>${done}</dd></div><div><dt>本月日志</dt><dd>${monthLogs}</dd></div></dl><p class="overview-note">${Number(today.slice(5, 7))}月的工作积累，从每一项完成开始</p>`, `<span class="month-label">${Number(today.slice(5, 7))}月</span>`) +
    panel('最近三天日志', `<p class="journal-intro">已记录 <b>${written}</b> / 3 天${written === 3 ? '，最近的工作都已记下' : '，忙碌过后也记得补上'}</p><div class="journal-days">${days.map((date, i) => {
      const log = myLogs.find(l => l.date === date);
      return `<button class="journal-day ${log ? 'is-written' : ''}" data-action="${log ? 'edit-log' : 'new-log-date'}" data-id="${esc(log?.id || date)}" aria-label="${['今天','昨天','前天'][i]} ${date} ${log ? '已填写，编辑日志' : '待填写，写日志'}"><span class="journal-label">${['今天','昨天','前天'][i]}</span><strong>${shortDate(date)}</strong><span class="journal-status">${log ? '✓ 已填写' : '＋ 待填写'}</span><small>${log ? '编辑记录' : i ? '补写日志' : '记录今天'}</small></button>`;
    }).join('')}</div>`, '<span class="section-caption">点击填写或编辑</span>') +
    panel('事项参与',`<div class="settings-list">${settingsRow('◇','我的事项参与','按年度或日期回顾本人经办与参与的事项','crm-participation')}</div>`) +
    panel('账号与安全', `<div class="settings-list">${settingsRow('◎', '个人资料', '查看账号、部门与岗位信息', 'profile-details')}${settingsRow('◇', '修改密码', '定期更新密码，保护工作账号', 'password-form')}</div>`) +
    panel('帮助与关于', `<div class="settings-list">${settingsRow('?', '使用帮助', '日志补写规则与常见问题', 'help')}${settingsRow('P', '关于潘多拉', `当前版本 ${APP_VERSION}`, 'about')}</div>`) +
    button('退出登录', 'confirm-logout', '', 'danger-button mine-logout') + '<p class="mine-footer">潘多拉 · 让工作有记录</p></div>';
}

function profileDetails() {
  open('个人资料', `<div class="profile-dialog"><div class="account-details">${[['姓名',user().name],['性别',user().gender || '未填写'],['身份证号',user().idNumber || '未填写'],['手机号',user().phone || '未填写'],['部门',user().department || '未设置'],['岗位',user().roleName || user().role]].map(([label,value]) => `<div><span>${label}</span><b>${esc(value)}</b></div>`).join('')}</div><p class="help-note">资料需要更正时，请联系公司管理员。</p></div>`);
}

function passwordForm() {
  open('修改密码', `<form class="modal-form" data-form="password"><p class="form-tip">修改成功后需重新登录，其他设备的登录也将失效。</p><label>原密码<input type="password" name="currentPassword" required autocomplete="current-password" placeholder="请输入原密码"></label><label>新密码<input type="password" name="newPassword" minlength="8" maxlength="64" required autocomplete="new-password" placeholder="请输入8～64位新密码"></label><label>确认新密码<input type="password" name="confirmPassword" minlength="8" maxlength="64" required autocomplete="new-password" placeholder="再次输入新密码"></label><p class="form-error" role="alert"></p><div class="modal-actions"><button class="primary-button" type="submit">确认修改</button></div></form>`);
}

function helpDialog() {
  open('使用帮助', `<div class="help-content"><section><h3>哪几天的日志可以补写？</h3><p>支持今天、昨天和前天，每人每天一篇。点击“写日志”或“我的”页面中的日期即可填写；已填写的日期可以继续编辑。</p></section><section><h3>更早的日志还能查看吗？</h3><p>可以。在日志页切换“近7天”“近30天”或“全部”，也可以搜索标题和正文。超过三天的日志只读，修改前的版本会保留。</p></section><section><h3>日志的可见范围是怎样的？</h3><p>员工只能看到自己的日志；团队长可以查看本部门员工和自己的日志；部门主管可以查看本部门成员的日志；创始人和管理员可以查看全部日志。</p></section><section><h3>任务如何创建与审核？</h3><p>在视图页点击“新建任务”。普通成员可申请创建本人任务，管理角色可选择管理范围内的负责人。新建任务由系统指定唯一直属上级审核。编辑和删除任务可指定审核人。收到申请的成员可在“消息”的“待我审核”中处理。</p></section><section><h3>任务进展和完成如何处理？</h3><p>负责人在任务详情里记录进展或标记完成。任务的创建、编辑和删除需审核，记录进展与完成任务直接生效。</p></section><section><h3>账号资料有误或忘记密码怎么办？</h3><p>请联系公司管理员核对账号信息。记得原密码时，可在“账号与安全”中修改密码。</p></section></div>`);
}

// ============ 路由渲染 ============
function render(preservePosition = false) {
  deferredRender = false;
  const selectors = ['.calendar-month-content','.calendar-agenda-scroll','.tile-scroll','.todo-grid-scroll','.main-content'];
  const positions = preservePosition ? selectors.flatMap(selector => [...root.querySelectorAll(selector)].map((el,index) => ({selector,index,top:el.scrollTop,left:el.scrollLeft}))) : [];
  const windowPosition = [window.scrollX,window.scrollY];
  // 「公司」下分日历与任务列表两个视图，两屏共用同一套外壳，切换时不跳版。
  const calendarActive = Boolean(state.token && state.user && state.route === 'calendar');
  document.body.classList.toggle('calendar-active', calendarActive);
  const dashboardActive = Boolean(state.token && state.user && state.route === 'dashboard');
  document.body.classList.toggle('dashboard-active', dashboardActive);
  document.querySelector('meta[name="theme-color"]').content = '#264f40';
  if (!state.token || !state.user) {
    root.innerHTML = loginPage();
    return;
  }
  // 资料不完善时只显示完善信息页，不允许使用其他功能
  if (state.user.profileComplete === false) {
    root.innerHTML = profileCompletePage();
    return;
  }
  if (state.route === 'calendar' && state.taskView === 'calendar') {
    const years = new Set([state.calendarDate.slice(0,4), ...(state.calendarMode === 'month' ? [] : calendarDates('week', state.calendarDate).map(day=>day.slice(0,4)))]);
    for (const year of years) void loadCalendarMetadata(year);
    if (state.calendarMode === 'week' && state.calendarDate < dayOffset(-6)) {
      if (state.db?.logSearchApi) {
        const dates = calendarDates('week', state.calendarDate);
        const weekKey = `${dates[0]}:${dates.at(-1)}`;
        if (!state.calendarLogs.weeks[weekKey] && !state.calendarLogs.loading[weekKey] && !state.calendarLogs.errors[weekKey]) {
          queueMicrotask(() => loadCalendarWeekLogs());
        }
      } else if (!state.logHistoryLoaded && !state.logLoading && !state.logError) {
        queueMicrotask(loadLogHistory);
      }
    }
  }
  const nav = [['dashboard','首页','⌂'],['logs','日志','✎'],['calendar','公司','▦'],['mine','我的','◯']];
  const pages = { dashboard, logs: logsPage, calendar: calendarPage, mine: minePage };
  root.innerHTML = `<div class="app-shell"><aside class="sidebar"><div class="brand"><span class="brand-mark">P</span><strong>潘多拉</strong></div><nav class="nav" aria-label="主导航">${nav.map(([route,label,icon]) => `<button class="nav-item ${state.route === route ? 'is-active' : ''}" data-route="${route}"><span class="nav-glyph">${icon}</span><span>${label}</span></button>`).join('')}</nav></aside><main class="main-content"><header class="topbar"><div class="mobile-brand"><span class="brand-mark">P</span><b>潘多拉</b></div><span class="version-label">工作台</span><button class="user-menu" data-route="mine" aria-label="进入我的页面">${person(user())}<span>›</span></button></header><div class="page-wrap ${state.route === 'dashboard' ? 'page-wrap--dashboard' : ''}">${pages[state.route]()}</div></main></div>`;
  hydrateAvatars();
  if (state.route === 'calendar' && state.taskView === 'crm') crm.mount(root.querySelector('#crm-root'));
  if (!preservePosition && state.calendarMode === 'week') {
    const scroll = root.querySelector('.calendar-agenda-scroll');
    const entries = [...root.querySelectorAll('[data-start-minute]')];
    const earliest = entries.length ? Math.min(...entries.map(el => Number(el.dataset.startMinute))) : 480;
    if (scroll) scroll.scrollTop = Math.max(0,earliest - 30);
  }
  const monthContent = root.querySelector('.calendar-month-content');
  const selectedWeek = monthContent?.querySelector('.calendar-day.is-selected')?.closest('.calendar-week-row');
  if (!preservePosition && selectedWeek && monthContent.scrollHeight > monthContent.clientHeight) {
    monthContent.scrollTop = Math.max(0, selectedWeek.getBoundingClientRect().top - monthContent.getBoundingClientRect().top - 36);
  }
  for (const position of positions) {
    const el = root.querySelectorAll(position.selector)[position.index];
    if (el) { el.scrollTop = position.top; el.scrollLeft = position.left; }
  }
  if (!preservePosition) scrollTodoSelection();
  if (preservePosition) window.scrollTo(...windowPosition);
}

// ============ 详情弹窗 ============
async function taskDetail(id) {
  const token = state.token;
  let t = visibleTasks(state.db, user()).find(t => t.id === id) || state.taskLookup[id];
  const remoteTasks = Boolean(state.db.taskSearchApi || state.db.calendarMonthSummaryApi);
  if (!t && !remoteTasks) return notify('没有查看这项任务的权限', true);
  if (!t || state.db.taskVersion || !Array.isArray(t.history)) {
    try {
      const detail = await api(`/tasks/${encodeURIComponent(id)}`);
      if (state.token !== token) return;
      const current = visibleTasks(state.db, user()).find(task => task.id === id) || state.taskLookup[id];
      if (current && (detail.revision ?? 0) < (current.revision ?? 0)) {
        t = current;
      } else {
        t = current ? Object.assign(current, detail) : detail;
        state.taskLookup[id] = t;
      }
    } catch (error) { return notify(error.message, true); }
  }
  const pending = state.db.requests.some(r => r.taskId === id && r.status === 'pending');
  const tag = taskTag(t);
  const tagRow = `<div class="detail-tag"><span>任务标签</span><span class="task-tag ${tag ? '' : 'task-tag--empty'}" style="${tag ? taskColorStyle(t) : `background:${LONG_TERM_COLOR};color:${LONG_TERM_FG}`}">${esc(tag ? tag.name : '长期任务 · 未设置标签')}</span></div>`;
  const logSummaries = [
    ...Object.values(state.calendarLogs.weeks).flatMap(week => week.items),
    ...(currentLogSearch()?.items || []),
    ...(state.db.logs || [])
  ];
  const linkedLogs = [...new Map(logSummaries.map(log => [log.id, log])).values()]
    .filter(log => log.taskId === id && canViewLog(user(), log.author))
    .sort((a, b) => b.date.localeCompare(a.date));
  const linkedLogList = linkedLogs.length ? `
    <section class="detail-history"><h3 class="section-label">关联日志</h3>
      ${linkedLogs.map(log => button(`${esc(log.title)}<span>${shortDate(log.date)}</span>`, 'log', log.id, 'linked-log')).join('')}
    </section>` : '';
  open(t.title, `<div class="detail-status">${statusPill(t.status)}${priorityPill(t.priority)}</div>${tagRow}<p class="detail-copy log-content">${esc(t.detail)}</p><div class="detail-owner"><b>负责人 · ${esc(names(t.owners))}</b><small>开始 · ${dueText(taskStartAt(t))}</small><small>结束 · ${dueText(t.dueAt)}</small><small>创建 · ${stamp(t.createdAt)}（精确到分钟）</small></div>` +
    (canWorkOnTask(user(), t) && t.status !== 'done' ? `<form class="modal-form" data-form="note" data-id="${esc(id)}"><label>记录进展<textarea name="note" maxlength="1000" rows="3" placeholder="今天完成了什么，还有什么待处理？" required></textarea></label><button class="soft-button" type="submit">保存进展</button></form>` : '') +
    (`<div class="detail-actions">${button((state.db.pins?.[user().id] || []).includes(id) ? '取消重点' : '关注为重点','pin',id)}${canWorkOnTask(user(),t) && t.status !== 'done' ? button('标记完成','complete',id,'primary-button') : ''}${!pending ? (canManageTask(user(),t) ? button('申请编辑','edit-task',id) : '') + (canDeleteTask(user(),t) ? button('申请删除','delete-task',id) : '') : ''}${pending ? '<span class="done-message">有变更等待审核，当前内容仍有效</span>' : ''}</div>`) +
    linkedLogList +
    `<div class="detail-history"><div class="section-label">执行与审核记录</div>${[...t.history].reverse().map(h => `<div class="history-item"><span></span><p class="log-content">${esc(h.text)}<small>${esc(userById(h.actor)?.name)} · ${stamp(h.at)}</small></p></div>`).join('')}</div>`);
  modal.dataset.task = id;
}

function reviewerCandidates() {
  return (state.db.allowedReviewers ?? state.db.members ?? []).filter(v => v.enabled !== false && v.id !== user().id);
}
const reviewerRole = v => v.roleName || v.role;
function reviewerTree(candidates, selected, query = '', path = {}) {
  const terms = query.trim().toLocaleLowerCase().split(/\s+/).filter(Boolean);
  const people = candidates.filter(v => terms.every(term => `${v.department || '未设置部门'} ${reviewerRole(v)} ${v.name}`.toLocaleLowerCase().includes(term)));
  const departments = [...new Set(people.map(v => v.department || '未设置部门'))].sort(organizationDepartmentOrder);
  const department = departments.includes(path.department) ? path.department : terms.length ? departments[0] || '' : '';
  const group = people.filter(v => (v.department || '未设置部门') === department).sort(organizationMemberOrder);
  const roles = [...new Set(group.map(reviewerRole))];
  const role = roles.includes(path.role) ? path.role : terms.length ? roles[0] || '' : '';
  path.department = department; path.role = role;
  const branch = (label, value, active, attribute) => `<button type="button" ${attribute}="${esc(value)}" aria-pressed="${active}" aria-controls="${attribute === 'data-reviewer-department' ? 'reviewer-roles' : 'reviewer-people'}"><span>${esc(label)}</span><span class="reviewer-next" aria-hidden="true">›</span></button>`;
  return `<div class="reviewer-cascade" aria-label="按部门、职位、人员选择审核人"><section class="reviewer-column" aria-label="选择部门"><h4>部门 <span aria-hidden="true">›</span></h4><div>${departments.map(value => branch(value,value,value === department,'data-reviewer-department')).join('') || '<p class="reviewer-placeholder">无匹配部门</p>'}</div></section><section class="reviewer-column" id="reviewer-roles" aria-label="选择职位"><h4>职位 <span aria-hidden="true">›</span></h4><div>${roles.map(value => branch(value,value,value === role,'data-reviewer-role')).join('') || '<p class="reviewer-placeholder">请先选择部门</p>'}</div></section><section class="reviewer-column" id="reviewer-people" aria-label="选择人员"><h4>人员</h4><div>${group.filter(v => reviewerRole(v) === role).sort((a,b) => a.name.localeCompare(b.name,'zh-CN')).map(v => `<label class="check-option"><input type="checkbox" data-reviewer-person value="${esc(v.id)}" ${selected.has(v.id) ? 'checked' : ''}><span>${esc(v.name)}</span></label>`).join('') || '<p class="reviewer-placeholder">请先选择职位</p>'}</div></section></div>`;
}
function renderReviewerMenu(picker) {
  const selected = new Set([...picker.querySelectorAll('[name="reviewers"]')].map(el => el.value));
  const path = {department:picker.dataset.department || '',role:picker.dataset.role || ''};
  picker.querySelector('[data-reviewer-tree]').innerHTML = reviewerTree(reviewerCandidates(),selected,picker.querySelector('[data-reviewer-query]').value,path);
  picker.dataset.department = path.department; picker.dataset.role = path.role;
}
function reviewerSelection(candidates, selected) {
  return `<p class="reviewer-count" aria-live="polite">已选 ${selected.size} 人</p><div class="reviewer-chips">${candidates.filter(v => selected.has(v.id)).map(v => `<input type="hidden" name="reviewers" value="${esc(v.id)}"><button type="button" data-reviewer-remove="${esc(v.id)}" aria-label="移除审核人 ${esc(v.name)}">${esc(v.name)}<span aria-hidden="true">×</span></button>`).join('')}</div>`;
}
function reviewerPicker() {
  const candidates = reviewerCandidates(), selected = new Set(candidates.length === 1 ? [candidates[0].id] : []);
  return `<fieldset class="reviewer-picker"><legend>审核人（可单选或多选）</legend><p class="panel-note">所有选定审核人通过后生效，任意一人驳回即结束申请。</p><label>查找审核人<input type="search" data-reviewer-query placeholder="输入姓名、职务或部门" autocomplete="off"></label><div data-reviewer-selected>${reviewerSelection(candidates,selected)}</div><div class="reviewer-tree" data-reviewer-tree>${reviewerTree(candidates,selected)}</div>${candidates.length ? '' : '<p class="panel-note">暂无其他启用成员可选。</p>'}</fieldset>`;
}
function filterReviewers(event) {
  if (event.isComposing || !event.target.matches('[data-reviewer-query]')) return;
  const picker = event.target.closest('.reviewer-picker');
  renderReviewerMenu(picker);
}
document.addEventListener('input',filterReviewers);
document.addEventListener('compositionend',filterReviewers);
document.addEventListener('change',event => {
  if (!event.target.matches('[data-reviewer-person]')) return;
  const picker = event.target.closest('.reviewer-picker');
  const selected = new Set([...picker.querySelectorAll('[name="reviewers"]')].map(el => el.value));
  if (event.target.checked) selected.add(event.target.value); else selected.delete(event.target.value);
  picker.querySelector('[data-reviewer-selected]').innerHTML = reviewerSelection(reviewerCandidates(),selected);
});
document.addEventListener('click',event => {
  const branch = event.target.closest('[data-reviewer-department],[data-reviewer-role]');
  if (branch) {
    const picker = branch.closest('.reviewer-picker');
    const choosingDepartment = branch.hasAttribute('data-reviewer-department');
    if (choosingDepartment) { picker.dataset.department = branch.dataset.reviewerDepartment; picker.dataset.role = ''; }
    else picker.dataset.role = branch.dataset.reviewerRole;
    renderReviewerMenu(picker);
    const target = picker.querySelector(choosingDepartment ? '#reviewer-roles' : '#reviewer-people');
    const menu = picker.querySelector('[data-reviewer-tree]');
    menu.scrollTo({left:Math.max(0,target.offsetLeft - menu.offsetLeft - menu.clientWidth + target.offsetWidth)});
    picker.querySelector(choosingDepartment ? '[data-reviewer-department][aria-pressed="true"]' : '[data-reviewer-role][aria-pressed="true"]')?.focus({preventScroll:true});
    return;
  }
  const remove = event.target.closest('[data-reviewer-remove]');
  if (!remove) return;
  const picker = remove.closest('.reviewer-picker');
  const selected = new Set([...picker.querySelectorAll('[name="reviewers"]')].map(el => el.value));
  selected.delete(remove.dataset.reviewerRemove);
  picker.querySelector('[data-reviewer-selected]').innerHTML = reviewerSelection(reviewerCandidates(),selected);
  renderReviewerMenu(picker);
  picker.querySelector('[data-reviewer-query]').focus({preventScroll:true});
});

function updateDirectReviewerNote(form) {
  if (!form) return;
  const candidates = state.db?.directReviewers || [];
  let message = '暂无直属上级，请联系管理员检查组织设置。';
  if (candidates.length === 1) message = `提交后由直属上级 ${candidates[0].name} 审核。`;
  if (candidates.length > 1) message = '有多位直属上级候选人，请联系管理员确认唯一审核人。';
  const note = form.querySelector('[data-direct-reviewer]');
  if (note.textContent !== message) note.textContent = message;
  form.querySelector('[type="submit"]').disabled = candidates.length !== 1 || Boolean(form.dataset.submitting);
}

async function taskForm(id = '') {
  const t = id ? visibleTasks(state.db,user()).find(t => t.id === id) || state.taskLookup[id] : null;
  if (id && !canManageTask(user(),t)) return notify('没有修改这项任务的权限', true);
  try { const tags = await api('/tags'); if (Array.isArray(tags)) state.db.tags = tags; }
  catch (error) { return notify(error.message,true); }
  const allowed = state.db.allowedAssignees?.length ? state.db.allowedAssignees : [user()];
  const owners = t?.owners || [user().id];
  const defaultDate = state.route === 'calendar' && state.taskView === 'calendar' ? state.calendarDate : dayOffset(1);
  const ownerField = isManager(user())
    ? `<fieldset class="assignee-field"><legend>负责人（可多选）</legend>${allowed.map(u => `<label class="check-option"><input type="checkbox" name="owners" value="${esc(u.id)}" ${owners.includes(u.id) ? 'checked' : ''}>${esc(u.name)} · ${esc(u.roleName || u.role)}</label>`).join('')}</fieldset>`
    : `<input type="hidden" name="owners" value="${esc(user().id)}"><p class="task-assignee-self">负责人 · ${esc(user().name)}</p>`;
  const tagField = tagChoices('tagId', t?.tagId);
  open(t ? '申请编辑任务' : '创建任务申请', `<form class="modal-form" data-form="task" data-id="${esc(id)}"><label>任务名称<input name="title" value="${esc(t?.title || '')}" maxlength="80" required></label>${ownerField}${tagField}<label>开始时间<input type="datetime-local" name="startAt" value="${t ? taskStartAt(t) : `${defaultDate}T09:00`}" step="60" required></label><label>结束时间<input type="datetime-local" name="dueAt" value="${t?.dueAt || `${defaultDate}T18:30`}" step="60" required></label><label>优先级<select name="priority">${Object.entries(PRIORITY).map(([priority,label]) => `<option value="${priority}" ${t?.priority === priority ? 'selected' : ''}>${label}</option>`).join('')}</select></label><label>任务说明<textarea name="detail" maxlength="2000" rows="4">${esc(t?.detail || '')}</textarea></label>${t ? `<label>申请原因（选填）<textarea name="proposeReason" maxlength="500" rows="2" placeholder="说明本次修改背景或原因，便于审核人判断"></textarea></label>${reviewerPicker()}` : '<p class="panel-note" data-direct-reviewer role="status"></p>'}<div class="modal-actions"><button class="primary-button" type="submit">${t ? '提交修改申请' : '提交创建申请'}</button></div></form>`);
  if (!t) updateDirectReviewerNote(modal.querySelector('[data-form="task"]'));
}

function tagEditor(id = '') {
  if (!isGlobal(user())) return;
  const editor = modal.querySelector('.tag-editor');
  if (!editor) return;
  const tag = state.db.tags.find(t => t.id === id);
  editor.hidden = false;
  editor.innerHTML = `<b>${tag ? '编辑标签' : '新建标签'}</b><label>标签名称<input name="tagName" maxlength="40" value="${esc(tag?.name || '')}" placeholder="请输入标签名称"></label><label>标签颜色<input name="tagColor" type="color" value="${esc(tag?.color || '#1abc9c')}"></label><div class="tag-editor-actions">${button('取消','tag-cancel','','ghost-button')}${button('保存标签','tag-save',id,'soft-button')}</div><p class="form-error" role="alert"></p>`;
  editor.querySelector('input').focus();
}

async function saveTag(id) {
  if (!isGlobal(user())) return;
  const editor = modal.querySelector('.tag-editor');
  const name = editor.querySelector('[name="tagName"]').value.trim();
  const color = editor.querySelector('[name="tagColor"]').value;
  const error = editor.querySelector('.form-error'), submit = editor.querySelector('[data-action="tag-save"]');
  if (!name || name.length > 40) { error.textContent = '标签名称需为 1～40 个字'; return; }
  submit.disabled = true; error.textContent = '';
  try {
    const tag = await api(`/admin/tags${id ? `/${encodeURIComponent(id)}` : ''}`, {method:id ? 'PUT' : 'POST',body:JSON.stringify({name,color})});
    state.db.tags = await api('/tags');
    const field = modal.querySelector('.tag-choices');
    const selected = id ? field.querySelector('input:checked')?.value || '' : tag.id;
    field.outerHTML = tagChoices('tagId',selected);
    notify(id ? '标签已更新，所有成员将使用最新标签' : '标签已新建并选中');
  } catch (e) { error.textContent = e.message; }
  finally { submit.disabled = false; }
}

function chooseLogDate() {
  const dates = [0, -1, -2].map(offset => dayOffset(offset)), labels = ['今天', '昨天', '前天'];
  open('选择日志日期', `<div class="date-choice-list">${dates.map((date, i) => {
    const log = state.db.logs.find(v => v.author === user().id && v.date === date);
    return `<button data-action="${log ? 'edit-log' : 'new-log-date'}" data-id="${esc(log?.id || date)}"><span><b>${labels[i]}</b><small>${shortDate(date)}</small></span><em>${log ? '已填写 · 编辑' : '待填写'}</em><i>›</i></button>`;
  }).join('')}</div><p class="date-choice-tip">仅支持今天、昨天和前天，每天一篇</p>`);
}

async function logForm(id = '', selectedDate = '') {
  const l = id ? await findFullLog(id) : null;
  if (id && !l) return;
  if (l && !canEditLog(user(), l)) return notify('只能编辑本人最近三天的日志', true);
  const logDate = l?.date || selectedDate || dateKey();
  const dateField = `<label>日志日期<input type="date" name="date" value="${logDate}" readonly></label>`;
  const sections = logSections(l?.content || '');
  const todos = (state.db.todos || []).filter(t => t.date === logDate);
  const initialContent = l ? sections.content : formatLogTodoLines(todos);
  const allMyTasks = visibleTasks(state.db, user()).filter(t => t.owners.includes(user().id) || (l?.taskId && t.id === l.taskId));
  const myTasks = [...allMyTasks].sort((a, b) => Number(b.id === l?.taskId) - Number(a.id === l?.taskId) || Number(a.status === 'done') - Number(b.status === 'done')).slice(0, 50);
  const originalTaskId = l?.taskId || '';
  const originalTaskOption = originalTaskId && !myTasks.some(t => t.id === originalTaskId)
    ? `<option value="${esc(originalTaskId)}" selected>保留原关联任务</option>` : '';
  const taskOptions = `<label>关联任务<select name="taskId" data-original-task="${esc(originalTaskId)}"><option value="">不关联任务</option>${originalTaskOption}${myTasks.map(t => `<option value="${esc(t.id)}" ${originalTaskId === t.id ? 'selected' : ''}>${esc(t.title)}</option>`).join('')}</select></label>`;
  const savedFields = l ? `<input type="hidden" name="title" value="${esc(l.title ?? '')}"><input type="hidden" name="tagId" value="${esc(l.tagId ?? '')}">` : '';
  const editSupplement = l && todos.length ? `<div class="log-todo-supplement">${button('补入当日事项','log-insert-todos','','text-button')}</div>` : '';
  open(l ? `编辑${shortDate(l.date)}日志` : '写工作日志', `
    <form class="modal-form" data-form="log" data-id="${esc(l?.id || '')}">
      ${dateField}${savedFields}${editSupplement}
      <label>今日完成<textarea name="content" maxlength="2800" rows="5" placeholder="记录完成的工作、结果和进展" required>${esc(initialContent)}</textarea></label>
      <label>下一步计划<textarea name="plan" maxlength="2800" rows="3" placeholder="接下来准备推进什么？">${esc(sections.plan)}</textarea></label>
      <label>问题与协助<textarea name="issues" maxlength="2800" rows="3" placeholder="有哪些阻塞，需要谁提供什么帮助？">${esc(sections.issues)}</textarea></label>
      <p class="panel-note">三个部分合计最多 3000 字，含段落标题。</p>
      <details${l?.taskId ? ' open' : ''}><summary>关联任务（可选）</summary>${taskOptions}</details>
      <div class="modal-actions"><button class="primary-button" type="submit">保存日志</button></div>
    </form>`);
}

async function loadLogComments(id) {
  if (state.logComments[id]?.status === 'loading') return;
  const token = state.token;
  state.logComments[id] = {status:'loading',items:state.logComments[id]?.items || []};
  try {
    const items = await api(`/logs/${encodeURIComponent(id)}/comments`);
    if (state.token !== token) return;
    if (!Array.isArray(items)) throw new Error('评论数据无效');
    state.logComments[id] = {status:'ready',items,checkedAt:Date.now()};
  } catch {
    if (state.token !== token) return;
    state.logComments[id] = {status:'error',items:[]};
  }
  refreshLogComments(id);
}

function logCommentsHtml(entry, id) {
  const comments = entry?.items || [];
  return entry?.status === 'loading' ? '<p class="panel-note" role="status">正在加载评论…</p>'
    : entry?.status === 'error' ? `<p class="panel-note" role="alert">评论加载失败，请重试 ${button('重试','retry-log-comments',id,'text-button')}</p>`
    : comments.length ? comments.map(c => `<div class="comment-item"><strong>${esc(c.authorName)}</strong> · ${stamp(c.createdAt)}<p>${esc(c.content)}</p></div>`).join('') : '<p class="panel-note">暂无评论</p>';
}

function refreshLogComments(id) {
  if (!modal.open || modal.dataset.log !== id) return;
  const heading = modal.querySelector('[data-comment-count]'), list = modal.querySelector('[data-log-comments]');
  const entry = state.logComments[id];
  if (heading) heading.textContent = `评论${entry?.status === 'ready' ? `（${entry.items.length}）` : ''}`;
  // Keep the textarea node, IME composition, focus and expanded versions intact.
  if (list) list.innerHTML = logCommentsHtml(entry,id);
}

async function findFullLog(id) {
  if (!state.db.logSearchApi) return visibleLogs(state.db,user()).find(log => log.id === id);
  const token = state.token;
  try {
    const data = await api('/logs/' + encodeURIComponent(id));
    if (state.token === token) return data;
  } catch (error) {
    if (state.token === token) notify(error.message,true);
  }
}

async function logDetail(id) {
  const l = await findFullLog(id);
  if (!l) return;
  const linked = l.taskId ? visibleTasks(state.db,user()).find(t => t.id === l.taskId) : null;
  const linkedBlock = l.taskId && (linked || state.db.taskSearchApi)
    ? `<div class="log-linked-task">${button(linked ? `关联任务 · ${esc(linked.title)}` : '查看关联任务', 'task', l.taskId, 'soft-button')}</div>` : '';
  const canComment = canViewLog(user(), l.author) && l.author !== user().id;
  let entry = state.logComments[id];
  if (!entry || (entry.status === 'ready' && Date.now() - entry.checkedAt > 30000)) {
    void loadLogComments(id);
    entry = state.logComments[id];
  }
  const comments = entry?.items || [];
  const commentsHtml = logCommentsHtml(entry,id);
  const commentForm = canComment ?
    `<form class="modal-form comment-form" data-form="log-comment" data-id="${esc(id)}"><label>发表评论<textarea name="content" maxlength="1000" rows="3" placeholder="对这篇日志的评论或批示…"></textarea></label><div class="modal-actions"><button class="primary-button" type="submit">发表评论</button></div></form>` :
    '<p class="panel-note">不能评论自己的日志，等待上级批示</p>';
  const versions = [...(l.versions || [])].sort((a, b) => String(b.at || '').localeCompare(String(a.at || '')));
  open(l.title, `<p class="detail-copy">${esc(userById(l.author)?.name)} · ${l.date}</p>${l.tagId ? tagBadge(l) : ''}<div class="detail-copy">${reportContent(l.content)}</div>${linkedBlock}<div class="detail-actions">${canEditLog(user(),l) ? button('编辑这篇日志','edit-log',id,'primary-button') : '<span class="done-message">仅可修改本人最近三天的日志</span>'}</div><div class="detail-history"><h3>修改记录（${versions.length}）</h3>${versions.map((v,i) => `<details class="version-item"><summary>历史版本 ${versions.length - i} · ${stamp(v.at)}</summary><b>${esc(v.title)}</b>${reportContent(v.content)}</details>`).join('') || '<p class="panel-note">尚无修改记录</p>'}</div><div class="detail-history"><h3 data-comment-count>评论${entry?.status === 'ready' ? `（${comments.length}）` : ''}</h3><div data-log-comments>${commentsHtml}</div>${commentForm}</div>`);
  modal.dataset.log = id;
}

function reviewerUnavailable(id) {
  const member = userById(id);
  return !member || member.enabled === false || !member.department || member.department === '待分配';
}

function reviewProgress(request) {
  if (!request.reviewers?.length) return '';
  const records = request.reviews || [];
  return `<section class="review-progress"><h3>审核进度 · ${records.filter(v => v.approve).length} / ${request.reviewers.length} 人通过</h3><p class="panel-note">所有选定审核人通过后生效，任意一人驳回即结束申请。</p><ul>${request.reviewers.map(id => {
    const record = records.find(v => v.reviewer === id);
    const status = record ? (record.approve ? '已通过' : '已驳回')
      : request.status !== 'pending' ? '已结束' : reviewerUnavailable(id) ? '账号不可用' : '待审核';
    return `<li><div><b>${esc(userById(id)?.name || id)}</b><span>${status}</span></div>${record ? `<small>${stamp(record.at)}</small>${record.reason ? `<p class="log-content">${esc(record.reason)}</p>` : ''}` : ''}</li>`;
  }).join('')}</ul></section>`;
}

function requestDetail(id) {
  const r = visibleRequests(state.db,user()).find(v => v.id === id);
  if (!r) return notify('无权查看申请',true);
  const fromMessages = Boolean(modal.dataset.messages);
  const view = v => v ? `<h3>${esc(v.title)}</h3><p>负责人 · ${esc(names(v.owners))}<br>开始 · ${dueText(taskStartAt(v))}<br>结束 · ${dueText(v.dueAt)}<br>${PRIORITY[v.priority]}</p><p class="log-content">${esc(v.detail)}</p>` : '<p>无</p>';
  const ownRequest = r.proposer === user().id;
  const reviews = r.reviews || [];
  const canWithdraw = r.status === 'pending' && (ownRequest || (isGlobal(user()) &&
    r.reviewers?.some(id => reviewerUnavailable(id) && !reviews.some(record => record.reviewer === id))));
  let resolution;
  if (r.status !== 'pending') {
    const actorLabel = r.status === 'withdrawn' ? '撤回人' : '审核人';
    resolution = `<p class="detail-copy">${r.status === 'withdrawn' ? '申请结果' : '审核结果'}：${requestStatus[r.status]}<br>${actorLabel}：${esc(userById(r.reviewer)?.name || actorLabel)} · ${stamp(r.reviewedAt || r.createdAt)}</p>`;
  } else if (canReviewRequest(user(),r)) {
    resolution = `<form class="modal-form" data-form="review" data-id="${esc(id)}"><label>审核备注（驳回必填）<textarea name="reason" maxlength="500" rows="3"></textarea></label><div class="modal-actions"><button class="ghost-button" name="decision" value="reject" type="submit">驳回</button><button class="primary-button" name="decision" value="approve" type="submit">审核通过</button></div></form>`;
  } else {
    const message = ownRequest ? '申请人不能自审，等待审核人处理。'
      : reviews.some(v => v.reviewer === user().id) ? '你已提交审核意见，等待其他审核人处理。' : '你未被指定为本次申请的审核人。';
    resolution = `<p class="detail-copy">${message}</p>`;
  }
  const withdraw = canWithdraw ? `<form data-form="withdraw-request" data-id="${esc(id)}"><div class="modal-actions"><button class="ghost-button" type="submit">撤回申请</button></div></form>` : '';
  const hasReviewDock = r.status === 'pending' && canReviewRequest(user(), r);
  open(`${kindLabel(r.kind)}任务申请`, `<div class="request-dialog-scroll"><div class="request-content">${r.before ? '<h4>原内容</h4>'+view(r.before) : ''}<h4>${r.kind === 'delete' ? '变更结果' : '申请内容'}</h4>${r.kind === 'delete' ? '<p>审核通过后归档删除，历史记录仍保留。</p>' : view(r.after)}<p class="panel-note">申请人：${esc(userById(r.proposer)?.name)} · ${stamp(r.createdAt)}</p>${r.proposeReason ? `<p class="log-content"><b>申请原因：</b>${esc(r.proposeReason)}</p>` : ''}${r.reason ? `<p class="log-content"><b>${r.status === 'withdrawn' ? '撤回说明' : '审核备注'}：</b>${esc(r.reason)}</p>` : ''}</div>${reviewProgress(r)}${hasReviewDock ? '' : resolution}${withdraw}</div>${hasReviewDock ? `<div class="request-review-dock">${resolution}</div>` : ''}`);
  modal.classList.toggle('request-dialog--review', hasReviewDock);
  if (fromMessages) {
    modal.dataset.messages = 'request';
    modal.querySelector('.request-content').insertAdjacentHTML('beforebegin', button('‹ 返回消息', 'messages-return', '', 'text-button messages-back'));
  }
}

async function openDayTasksModal(date, page = 1) {
  open(`${shortDate(date)} · 加载中`, '<p class="panel-note">正在加载当天任务…</p>');
  try {
    const res = await api(`/calendar/day-tasks?date=${encodeURIComponent(date)}&page=${page}&size=20`);
    const items = res.items || [];
    items.forEach(t => { state.taskLookup[t.id] = t; });
    const total = Number(res.total ?? items.length);
    const totalPages = Math.max(1, Number(res.totalPages ?? 1));
    const currentPage = Math.max(1, Number(res.page ?? page));
    const listHtml = items.map(t => `<button class="overflow-task" data-action="task" data-id="${esc(t.id)}">${tagBadge(t)}<b>${esc(t.title)}</b><small>${taskPeriodText(t)} · ${STATUS[t.status]}</small></button>`).join('') || '<p class="panel-note">当天没有任务安排</p>';
    const pagerHtml = totalPages > 1
      ? `<div class="list-pager"><button type="button" class="soft-button" data-action="calendar-day-prev" data-id="${esc(date)}:${currentPage}" ${currentPage <= 1 ? 'disabled' : ''}>上一页</button><span>第 ${currentPage} / ${totalPages} 页</span><button type="button" class="soft-button" data-action="calendar-day-next" data-id="${esc(date)}:${currentPage}" ${currentPage >= totalPages ? 'disabled' : ''}>下一页</button></div>`
      : '';
    open(`${shortDate(date)} · ${total} 项任务`, `<div class="overflow-task-list">${listHtml}</div>${pagerHtml}`);
  } catch (e) {
    open(`${shortDate(date)} · 加载失败`, `<p class="panel-note">${esc(e.message || '加载当天任务失败')}</p>`);
  }
}

// ============ 操作分发 ============
async function action(name, id, trigger = null) {
  if (name === 'crm-open') {
    if (!crm.allowed()) return;
    if (state.taskView !== 'crm') state.prevTaskView = state.taskView;
    state.route = 'calendar';
    state.taskView = 'crm';
    render();
    return crm.enter();
  }
  if (name === 'crm-open-business' || name === 'crm-open-customer' || name === 'crm-open-service-item') {
    if (!crm.allowed()) return notify('请在已授权的手机 App 中打开客户管理', true);
    close();
    if (state.taskView !== 'crm') state.prevTaskView = state.taskView;
    state.route = 'calendar';
    state.taskView = 'crm';
    render();
    return crm.action(name === 'crm-open-customer' ? 'customer' : 'service-item', id);
  }
  if (name.startsWith('crm-')) return crm.action(name.slice(4),id);
  if (name === 'todo-jump') return pickDate({value:state.todoDate,title:'选择事项日期',onSelect(value){state.todoDate=value;render(true);scrollTodoSelection();}});
  if (name === 'todo-color') return todoColorForm(id);
  if (name === 'log-insert-todos') return insertLogTodos();
  if (name.startsWith('directory-')) return directoryAction(name,id);
  if (name === 'calendar-metadata-retry') return loadCalendarMetadata(state.calendarDate.slice(0,4), true);
  if (name === 'messages-open') {
    state.messageFilter = 'all'; openMessages();
    try { await loadWorkspace(); render(); if (modal.dataset.messages === 'list') openMessages(); }
    catch (e) { notify(e.message,true); }
    return;
  }
  if (name === 'messages-return') return openMessages();
  if (name === 'messages-read') { markMessagesRead(allMessages(), true); render(); return openMessages(); }
  if (name === 'notification') return notificationDetail(id);
  if (name === 'tag-new') return tagEditor();
  if (name === 'tag-edit') return tagEditor(id);
  if (name === 'tag-save') return saveTag(id);
  if (name === 'tag-cancel') { const editor = modal.querySelector('.tag-editor'); if (editor) { editor.hidden = true; editor.innerHTML = ''; } return; }
  if (name === 'calendar-overflow') {
    state.calendarDate = id;
    if (state.db?.calendarMonthSummaryApi) return openDayTasksModal(id, 1);
    const tasks = currentCalendarTasks().filter(t => taskOccursOn(t,id));
    return open(`${shortDate(id)} · ${tasks.length} 项任务`, `<div class="overflow-task-list">${tasks.map(t => `<button class="overflow-task" data-action="task" data-id="${esc(t.id)}">${tagBadge(t)}<b>${esc(t.title)}</b><small>${taskPeriodText(t)} · ${STATUS[t.status]}</small></button>`).join('')}</div>`);
  }
  if (name === 'calendar-day-prev' || name === 'calendar-day-next') {
    const [dateStr, pStr] = String(id || '').split(':');
    return openDayTasksModal(dateStr, Math.max(1, Number(pStr) + (name === 'calendar-day-next' ? 1 : -1)));
  }
  if (name === 'task-page-prev') {
    if (state.taskSearch.page > 1) void loadTaskSearch(state.taskSearch.page - 1);
    return;
  }
  if (name === 'task-page-next') {
    if (state.taskSearch.page < state.taskSearch.totalPages) void loadTaskSearch(state.taskSearch.page + 1);
    return;
  }
  if (name === 'task-search-retry') return void loadTaskSearch(state.taskSearch.page || 1);
  if (name === 'todo-reschedule') {
    const todo = state.db.todos.find(t => t.id === id);
    if (todo) open('事项改期', `<form class="modal-form" data-form="todo-move" data-id="${esc(id)}"><p>${esc(todo.title)}</p><label>移动到日期<input type="date" name="date" min="${dateKey()}" value="${todo.date < dateKey() ? dateKey() : todo.date}" required></label><button type="submit" class="primary-button">确认改期</button></form>`);
    return;
  }
  if (name === 'calendar-week-prev' || name === 'calendar-week-next') {
    state.calendarDate = shiftCalendar(state.calendarDate,'week',name === 'calendar-week-prev' ? -1 : 1);
    render(); await loadCalendarTasks(); return;
  }
  if (name === 'calendar-back') return pickDate({value:state.calendarDate,title:'选择日历日期',onSelect(value){state.calendarDate=value;render();void loadCalendarTasks();}});
  if (name === 'all-tasks') {state.route='calendar';state.taskView='list';state.filter='unfinished';state.taskQuery='';state.taskPriority='';render();window.scrollTo(0,0);if (state.db?.taskSearchApi) void loadTaskSearch(1);return;}
  if (name === 'todo-calendar') { state.todoMode = state.todoMode === 'month' ? 'week' : 'month'; render(true); scrollTodoSelection(); return; }
  if (name === 'todo-overflow') return openTodoDay(id);
  if (name === 'todo-today') { state.todoDate = dateKey(); render(true); scrollTodoSelection(); return; }
  if (name === 'todo-select') { state.todoDate = id; if (state.route !== 'dashboard') state.route = 'dashboard'; render(true); scrollTodoSelection(); return; }
  if (name === 'todo-month-prev') return shiftTodoMonth(-1);
  if (name === 'todo-month-next') return shiftTodoMonth(1);
  if (name === 'todo-toggle') return todoAction(`/todos/${id}/toggle`, '事项状态已更新', 'POST', trigger);
  if (name === 'todo-delete') return todoAction(`/todos/${id}`, '事项已删除', 'DELETE', trigger);
  if (name === 'task' || name === 'task-row') return taskDetail(id);
  if (name === 'new-task' || name === 'edit-task') return taskForm(id);
  if (name === 'new-log') return chooseLogDate();
  if (name === 'new-log-date') return logForm('', id);
  if (name === 'edit-log') return logForm(id);
  if (name === 'log') return logDetail(id);
  if (name === 'request') { const r = visibleRequests(state.db,user()).find(r => r.id === id); if (r) markMessagesRead([r]); render(); return requestDetail(id); }
  if (name === 'company-highlights') return highlightsDetail();
  if (name === 'highlight') {
    const item = (state.db.highlights || []).find(h => h.id === id);
    if (item) return highlightsDetail(item.kind, id);
    return;
  }
  if (name === 'profile-details') return profileDetails();
  if (name === 'change-avatar') return document.querySelector('#avatar-file')?.click();
  if (name === 'clear-task-search') { setTaskFilters({query:'',priority:'',filter:'all'}); render(); void loadTaskSearch(); return; }
  if (name === 'password-form') return passwordForm();
  if (name === 'help') return helpDialog();
  if (name === 'about') return open('关于潘多拉', `<div class="about-content"><span class="brand-mark">P</span><h3>潘多拉</h3><p>智能掌上工作系统</p><span class="about-version">版本 ${APP_VERSION}</span><p class="help-note">让任务有进展，让工作有记录。</p></div>`);
  if (name === 'confirm-logout') return open('退出登录', `<p class="detail-copy">确认退出当前账号？再次使用时需要登录。</p><div class="detail-actions confirm-actions">${button('取消','cancel-dialog')}${button('确认退出','logout','','primary-button')}</div>`);
  if (name === 'cancel-dialog') return close();
  if (name === 'logout') return logoutOnDevice();
  if (name === 'clear-log-filters') { resetLogFilters(); render(); if (state.db.logSearchApi) await searchLogs(); return; }
  if (name === 'retry-log-history' || name === 'directory-retry') {
    if (name === 'retry-log-history' && state.route === 'calendar' && state.taskView === 'calendar' && state.calendarMode === 'week' && state.db?.logSearchApi) {
      return loadCalendarWeekLogs(true);
    }
    return loadLogHistory();
  }
  if (name === 'more-logs') return searchLogs(true);
  if (name === 'retry-log-comments') { const loading = loadLogComments(id); refreshLogComments(id); return loading; }
  if (name === 'pin') return runExclusive(`pin:${id}`, trigger, async () => {
    const keepTask = modal.open && modal.dataset.task === id;
    const ok = await save(async () => { await api(`/tasks/${id}/pin`, { method: 'POST' }); }, '个人重点已更新', { keepOpen: keepTask });
    if (ok && keepTask && modal.open && modal.dataset.task === id) await taskDetail(id);
  });
  if (name === 'complete') return open('确认完成任务', `<p class="detail-copy">此操作会将整项任务标记完成，其他负责人也会看到已完成状态，无需审核。</p><div class="detail-actions confirm-actions">${button('确认完成','confirm-complete',id,'primary-button')}${button('返回任务','task',id)}</div>`);
  if (name === 'confirm-complete') return runExclusive(`complete:${id}`, trigger, () => save(async () => { await api(`/tasks/${id}/complete`, { method: 'POST' }); },'任务已完成，无需审核'));
  if (name === 'delete-task') {
    const task = visibleTasks(state.db,user()).find(t => t.id === id) || state.taskLookup[id];
    if (!canDeleteTask(user(),task)) return notify('只有任务负责人或管理员、创始人可以申请删除任务',true);
    return open('申请删除任务', `<form class="modal-form" data-form="task-delete" data-id="${esc(id)}"><p class="panel-note">审核通过前任务继续有效。通过后任务归档，操作记录保留。</p><label>申请原因（选填）<textarea name="proposeReason" maxlength="500" rows="2" placeholder="说明申请删除原因，便于审核人判断"></textarea></label>${reviewerPicker()}<div class="modal-actions"><button type="submit" class="primary-button" data-action="confirm-delete" data-id="${esc(id)}">提交删除申请</button>${button('返回任务','task',id)}</div></form>`);
  }
  if (name === 'today') state.calendarDate = dateKey();
  render();
  await loadCalendarTasks();
}

// ============ 事件绑定 ============
let suppressTodoClickUntil = 0, movingTodo = false;
async function moveTodo(id, date) {
  if (movingTodo) return false;
  const todo = state.db.todos?.find(t => t.id === id);
  if (!todo || todo.date === date) return false;
  if (!isValidDate(date) || date < dateKey()) { notify('只能移到今天及以后的日期',true); return false; }
  movingTodo = true;
  const token = state.token;
  try {
    const saved = await api(`/todos/${encodeURIComponent(id)}/date`, {method:'PUT',body:JSON.stringify({date})});
    if (state.token !== token) return false;
    const current = state.db.todos?.find(t => t.id === id);
    if (current) Object.assign(current,saved);
    todoDateVersion++;
    render(true); refreshTodoDialog();
    notify(`已移至 ${shortDate(date)}`,false,saved.moveToken ? async () => {
      try {
        const restored = await api(`/todos/${encodeURIComponent(id)}/date/undo`,{method:'POST',body:JSON.stringify({token:saved.moveToken})});
        if (state.token !== token) return;
        const current = state.db.todos?.find(t => t.id === id);
        if (current) Object.assign(current,restored);
        todoDateVersion++;
        render(true); refreshTodoDialog(); notify('已撤销改期');
      } catch (error) { notify(error.message,true); }
    } : null);
    return true;
  } catch (error) { notify(error.message,true); return false; }
  finally { movingTodo = false; }
}
let draggedTodo = '', touchDrag = null, dragContext = null;
const clearDropTarget = () => document.querySelectorAll('.is-drop-target,.is-invalid-drop').forEach(el => el.classList.remove('is-drop-target','is-invalid-drop'));
function beginTodoDrag(item,x,y,touch = false) {
  const source = state.db.todos?.find(t => t.id === item.dataset.todoDrag);
  if (!source || movingTodo || dragContext) return false;
  dragContext = {sheet:modal.open && modal.dataset.todo === 'overflow',scroll:modal.scrollTop,listScroll:modal.querySelector('.todo-list')?.scrollTop || 0,x:window.scrollX,y:window.scrollY};
  const ghost = document.createElement('div'); ghost.className = 'todo-drag-ghost'; ghost.textContent = source.title;
  if (touch) { ghost.style.left = `${x}px`; ghost.style.top = `${y}px`; document.body.append(ghost); }
  dragContext.ghost = ghost;
  if (dragContext.sheet) modal.close();
  document.body.classList.add('todo-dragging');
  document.body.classList.toggle('todo-touch-drag',touch);
  root.querySelector('.todo-calendar')?.insertAdjacentHTML('beforeend','<p class="todo-drop-feedback" role="status">拖到目标日期，松手改期</p>');
  return true;
}
function highlightTodoTarget(cell) {
  clearDropTarget();
  const status = root.querySelector('.todo-drop-feedback');
  if (!cell) { if(status) status.textContent = '拖到目标日期，松手改期'; return; }
  const invalid = cell.dataset.todoDrop < dateKey();
  cell.classList.add(invalid ? 'is-invalid-drop' : 'is-drop-target');
  if(status) status.textContent = invalid ? '不能移至过去日期' : `移至 ${shortDate(cell.dataset.todoDrop)}`;
}
async function endTodoDrag(cell,cancelled = false) {
  if (!dragContext) return;
  const context = dragContext, id = draggedTodo;
  dragContext = null; draggedTodo = '';
  clearDropTarget(); document.body.classList.remove('todo-dragging','todo-touch-drag'); context.ghost?.remove();
  root.querySelector('.todo-drop-feedback')?.remove();
  window.scrollTo(context.x,context.y);
  suppressTodoClickUntil = Date.now()+650;
  const moved = !cancelled && cell && cell.dataset.todoDrop >= dateKey() ? await moveTodo(id,cell.dataset.todoDrop) : false;
  if (!cancelled && cell && cell.dataset.todoDrop < dateKey()) notify('不能移至过去日期',true);
  if (context.sheet && !moved) {
    openTodoDay(); modal.scrollTop = context.scroll;
    const list = modal.querySelector('.todo-list'); if(list) list.scrollTop = context.listScroll;
  }
  if (!moved && deferredRender && !modal.open) refreshView();
}
document.addEventListener('dragstart', e => {
  const item = e.target.closest('[data-todo-drag]'); if (!item) return;
  draggedTodo = item.dataset.todoDrag;
  e.dataTransfer.setData('text/plain',draggedTodo); e.dataTransfer.effectAllowed = 'move';
  // Keep the native source attached while the browser captures its drag image.
  queueMicrotask(() => { if (draggedTodo) beginTodoDrag(item,e.clientX,e.clientY); });
});
document.addEventListener('dragover', e => {
  const cell = e.target.closest('[data-todo-drop]'); if (!draggedTodo) return;
  e.preventDefault(); highlightTodoTarget(cell);
  if(e.dataTransfer) e.dataTransfer.dropEffect = cell && cell.dataset.todoDrop >= dateKey() ? 'move' : 'none';
});
document.addEventListener('drop', e => {
  if (!draggedTodo) return;
  e.preventDefault(); void endTodoDrag(e.target.closest('[data-todo-drop]'));
});
document.addEventListener('dragend', () => { if(dragContext) void endTodoDrag(null,true); draggedTodo = ''; });
document.addEventListener('pointerdown', e => {
  const item = e.target.closest('[data-todo-drag]');
  if (!item || e.pointerType !== 'touch' || movingTodo) return;
  touchDrag = {id:item.dataset.todoDrag,x:e.clientX,y:e.clientY,active:false};
  touchDrag.timer = setTimeout(() => {
    if (!touchDrag) return;
    touchDrag.active = true; draggedTodo = touchDrag.id;
    if (!beginTodoDrag(item,touchDrag.x,touchDrag.y,true)) { touchDrag = null; return; }
    navigator.vibrate?.(25);
  },350);
});
document.addEventListener('touchmove', e => {
  if (!touchDrag || !e.touches[0]) return;
  const touch = e.touches[0];
  if (!touchDrag.active) {
    if (Math.hypot(touch.clientX-touchDrag.x,touch.clientY-touchDrag.y)>10) { clearTimeout(touchDrag.timer); touchDrag=null; }
    return;
  }
  e.preventDefault();
  if (dragContext?.ghost) { dragContext.ghost.style.left = `${touch.clientX}px`; dragContext.ghost.style.top = `${touch.clientY}px`; }
  highlightTodoTarget(document.elementFromPoint(touch.clientX,touch.clientY)?.closest('[data-todo-drop]'));
},{passive:false});
function finishTouchDrag(e) {
  if (!touchDrag) return;
  clearTimeout(touchDrag.timer);
  const drag = touchDrag; touchDrag = null;
  if (drag.active) void endTodoDrag(document.querySelector('.is-drop-target,.is-invalid-drop'),e.type === 'touchcancel');
}
document.addEventListener('touchend',finishTouchDrag);
document.addEventListener('touchcancel',finishTouchDrag);
document.addEventListener('keydown', e => {
  if (e.target.matches('tr[data-action]') && ['Enter',' '].includes(e.key)) { e.preventDefault(); action('task',e.target.dataset.id); }
  if (e.key === 'Escape' && dragContext) { e.preventDefault(); clearTimeout(touchDrag?.timer); touchDrag = null; void endTodoDrag(null,true); }
});
document.addEventListener('click', async e => {
  if (Date.now() < suppressTodoClickUntil && e.target.closest('[data-todo-drag],[data-todo-drop]')) { e.preventDefault(); return; }
  const el = e.target.closest('button, tr[data-action]'); if (!el) return;
  if (el.dataset.messageFilter) { state.messageFilter = el.dataset.messageFilter; openMessages(); return; }
  if (el.hasAttribute('data-close')) return close();
  if (el.dataset.route) {
    if (state.route === 'calendar' && state.taskView === 'crm' && el.dataset.route !== 'calendar') crm.dismiss();
    state.route = el.dataset.route;
    if (state.route === 'calendar' && state.taskView === 'crm' && !crm.allowed()) state.taskView = state.prevTaskView || 'calendar';
    render(); window.scrollTo(0,0);
    if (state.route === 'calendar' && state.taskView === 'directory') void loadDirectory();
    void loadCalendarTasks();
    void loadTaskSearch();
    if (state.route === 'calendar' && state.taskView === 'crm') void crm.enter();
    if (state.route === 'logs' && state.db.logSearchApi) void searchLogs();
    return;
  }
  if (el.dataset.filter) {
    setTaskFilters({filter:el.dataset.filter});
    render();
    void loadTaskSearch();
    return;
  }
  if (el.dataset.mode) { state.calendarMode=el.dataset.mode; close(); render(); void loadCalendarTasks(); return; }
  if (el.dataset.taskView) {
    const nextView = el.dataset.taskView;
    if (nextView === 'crm') {
      if (!crm.allowed()) return;
      if (state.taskView !== 'crm') state.prevTaskView = state.taskView;
      state.taskView = 'crm';
      render();
      void crm.enter();
      return;
    }
    if (state.taskView === 'crm') crm.dismiss();
    state.taskView = nextView;
    render();
    if (state.taskView === 'directory') void loadDirectory();
    void loadCalendarTasks();
    void loadTaskSearch();
    return;
  }
  if (el.dataset.day) { state.calendarDate=el.dataset.day; render(); void loadCalendarTasks(); return; }
  if (el.dataset.logRange) {
    state.logRange = el.dataset.logRange;
    state.logFrom = ''; state.logTo = '';
    render();
    if (state.db.logSearchApi || state.logRange !== '7') await loadLogHistory();
    return;
  }
  if (el.dataset.action) action(el.dataset.action, el.dataset.id, el);
});

function readAvatarFile(file) {
  if (!file || !['image/jpeg','image/png','image/webp'].includes(file.type) || file.size > 8 * 1024 * 1024)
    return Promise.reject(new Error('请选择 8 MB 以内的 JPG、PNG 或 WebP 图片'));
  return new Promise((resolve, reject) => {
    const image = new Image(), source = URL.createObjectURL(file);
    image.onload = () => {
      const side = Math.min(image.naturalWidth, image.naturalHeight);
      const canvas = document.createElement('canvas'); canvas.width = 256; canvas.height = 256;
      const context = canvas.getContext('2d');
      if (!context) { URL.revokeObjectURL(source); reject(new Error('无法处理这张图片')); return; }
      context.drawImage(image, (image.naturalWidth - side) / 2, (image.naturalHeight - side) / 2, side, side, 0, 0, 256, 256);
      URL.revokeObjectURL(source);
      resolve(canvas.toDataURL('image/jpeg', 0.82));
    };
    image.onerror = () => { URL.revokeObjectURL(source); reject(new Error('无法读取这张图片')); };
    image.src = source;
  });
}

// 任务搜索：输入一两个字就即时过滤下方列表，不必再点「筛选」。
function updateTaskSearch(e) {
  const input = e.target;
  if (e.isComposing || !input.matches?.('[data-task-query]')) return;
  setTaskFilters({query:input.value});
  if (taskSearchActive()) {
    clearTimeout(taskSearchTimer);
    taskSearchTimer = setTimeout(() => {
      void loadTaskSearch();
    }, 250);
    return;
  }
  const start = input.selectionStart, end = input.selectionEnd;
  render(true);
  const field = root.querySelector('[data-task-query]');
  if (field) { field.focus({preventScroll:true}); field.setSelectionRange(start,end); }
}
document.addEventListener('input', updateTaskSearch);
function renderLogResults() {
  if (state.route !== 'logs' || !root.querySelector('.log-filter')) { render(); return; }
  const template = document.createElement('template');
  template.innerHTML = logsPage();
  for (const selector of ['.log-results','.log-filter-summary']) {
    const current = root.querySelector(selector), replacement = template.content.querySelector(selector);
    if (current && replacement) current.replaceWith(replacement);
  }
  root.querySelector('.log-filter').setAttribute('aria-busy',template.content.querySelector('.log-filter').getAttribute('aria-busy'));
}
function updateLogSearch(event) {
  if (event.isComposing || !event.target.matches('[data-form="log-filter"] [name="query"]')) return;
  state.logQuery = event.target.value;
  renderLogResults();
  if (state.db.logSearchApi) {
    clearTimeout(logSearchTimer);
    logSearchTimer = setTimeout(() => { if (state.route === 'logs' && state.db?.logSearchApi) void searchLogs(); }, 250);
  }
}
document.addEventListener('input', updateLogSearch);
document.addEventListener('compositionend', updateLogSearch);
function updateDirectorySearch(event) {
  if (event.isComposing || !event.target.matches('[data-directory-query]')) return;
  const value = event.target.value;
  state.directoryQuery = value; render(true);
  const field = root.querySelector('[data-directory-query]');
  if (field) { field.focus({preventScroll:true}); }
}
document.addEventListener('input', updateDirectorySearch);
document.addEventListener('compositionend', updateDirectorySearch);
document.addEventListener('compositionend', updateTaskSearch);

document.addEventListener('change', async e => {
  if (e.target.matches('[data-log-select]')) {
    const form = e.target.closest('form');
    readLogFilters(form); render();
    if (state.db.logSearchApi || state.logRange !== '7') await loadLogHistory();
    return;
  }
  if (e.target.matches('[data-task-select]')) {
    // 选完优先级立即生效，不需要再点「筛选」
    const form = e.target.closest('[data-form="task-filter"]');
    const data = form ? new FormData(form) : null;
    if (data) setTaskFilters({query:data.get('query') || '',priority:data.get('priority') || ''});
    render();
    void loadTaskSearch();
    return;
  }
  if (e.target.matches('[data-calendar-date]')) {
    if (!e.target.value) return;
    state.calendarDate = e.target.value;
    state.calendarMode = 'week';
    state.taskView = 'calendar';
    render();
    await loadCalendarTasks();
    return;
  }
  if (e.target.id !== 'avatar-file' || !e.target.files?.[0]) return;
  try {
    const avatarData = await readAvatarFile(e.target.files[0]);
    await api('/auth/profile/avatar', { method: 'PUT', body: JSON.stringify({ avatarData }) });
    await loadWorkspace();
    close(); render(); notify('头像已更新');
  } catch (err) { notify(err.message, true); }
  finally { e.target.value = ''; }
});

document.addEventListener('submit', async e => {
  e.preventDefault(); const form=e.target, fd=new FormData(form), v=Object.fromEntries(fd.entries()), id=form.dataset.id;
  if (form.dataset.form === 'directory-search') { state.directoryQuery=v.query || ''; render(true); return; }
  if (form.dataset.form === 'log-filter') { readLogFilters(form); render(); if (state.db.logSearchApi || state.logRange !== '7') await loadLogHistory(); return; }
  if (form.dataset.form === 'task-filter') { setTaskFilters({query:v.query || '',priority:v.priority || ''}); render(); void loadTaskSearch(); return; }
  if (form.dataset.form === 'login') {
    try {
      const r = await api('/auth/login', { method: 'POST', body: JSON.stringify({ identifier: v.identifier, password: v.password }) });
      state.token = r.token; localStorage.setItem('pandora.token', r.token);
      if (r.logoutToken) localStorage.setItem(logoutKey,r.logoutToken);
      await loadWorkspace(); close(); render(); notify(`欢迎，${state.user.name}`);
    } catch (err) { notify(err.message, true); }
    return;
  }
  if (form.dataset.form === 'profile') {
    const error = form.querySelector('.form-error') || form.appendChild(document.createElement('div'));
    error.className = 'form-error'; error.textContent = '';
    try {
      const updated = await api('/auth/profile', { method: 'PUT', body: JSON.stringify({ name: v.name, gender: v.gender, idNumber: v.idNumber }) });
      state.user = { ...state.user, ...updated };
      await loadWorkspace(); close(); render();
      notify('个人信息已完善，欢迎使用');
    } catch (err) { notify(err.message, true); }
    return;
  }
  if (!state.token) return notify('请先登录', true);
  if (form.dataset.form === 'password') {
    const error = form.querySelector('.form-error'), submit = form.querySelector('[type="submit"]');
    error.textContent = '';
    if (v.newPassword !== v.confirmPassword) { error.textContent = '两次输入的新密码不一致'; return; }
    submit.disabled = true; submit.textContent = '正在修改…';
    try {
      await api('/auth/password', { method: 'POST', body: JSON.stringify({ currentPassword: v.currentPassword, newPassword: v.newPassword }) });
      logout(); notify('密码已修改，请使用新密码登录');
    } catch (err) {
      if (form.isConnected) error.textContent = err.message;
      else notify(err.message, true);
    } finally {
      submit.disabled = false; submit.textContent = '确认修改';
    }
    return;
  }
  if (['task','task-delete'].includes(form.dataset.form)) {
    v.owners=fd.getAll('owners'); delete v.reviewers;
    const proposeReason = (v.proposeReason || '').trim();
    delete v.proposeReason;
    const deleting = form.dataset.form === 'task-delete';
    if (!deleting && !id && state.db.directReviewers?.length !== 1) return updateDirectReviewerNote(form);
    const reviewers = fd.getAll('reviewers');
    if ((deleting || id) && !reviewers.length) { form.querySelector('[data-reviewer-query]').focus(); return notify('请选择至少一位审核人',true); }
    return submitOnce(form, () => save(() => submitWrite(form,'/tasks/requests',{
      kind: deleting ? 'delete' : id ? 'edit' : 'create', taskId:id || undefined, values:deleting ? undefined : v,
      ...(proposeReason ? {proposeReason} : {}),
      ...(deleting || id ? {reviewers} : {})
    }), deleting ? '删除申请已提交' : id ? '任务修改申请已提交' : '任务创建申请已提交'));
  }
  if (form.dataset.form === 'event-note') return submitOnce(form, async () => {
    try {
      await api('/events/' + encodeURIComponent(id) + '/my-note', {method:'PUT', body:JSON.stringify({content:v.content})});
      notify(v.content.trim() ? '个人备注已保存' : '备注已删除');
    } catch (error) { notify(error.message,true); }
  });
  if (form.dataset.form === 'note') return submitOnce(form, async () => {
    const keepTask = modal.open && modal.dataset.task === id;
    const ok = await save(() => submitWrite(form,`/tasks/${encodeURIComponent(id)}/progress`,{text:v.note}),'工作进展已保存',{keepOpen:keepTask});
    if (ok && keepTask && modal.open && modal.dataset.task === id) await taskDetail(id);
  });
  if (form.dataset.form === 'log') {
    if (!v.content?.trim()) return notify('请填写今日完成的工作', true);
    v.content = composeLogSections(v);
    if (v.content.length > 3000) return notify('日志内容合计不能超过 3000 字', true);
    if (id && v.taskId === form.elements.taskId.dataset.originalTask) delete v.taskId;
    return submitOnce(form, () => save(
      () => submitWrite(form,'/logs',{logId:id || undefined,values:v}),`${shortDate(v.date)}日志已保存`));
  }
  if (form.dataset.form === 'todo-color') {
    return submitOnce(form, async () => {
      try { await api(`/todos/${encodeURIComponent(id)}/color`, {method:'PUT',body:JSON.stringify({color:v.color})}); await loadWorkspace(); close(); render(true); notify('事项颜色已更新'); }
      catch (error) { notify(error.message,true); }
    });
  }
  if (form.dataset.form === 'todo-move') {
    if (await moveTodo(id,v.date)) { close(); render(true); } return;
  }
  if (form.dataset.form === 'todo') {
    const title = v.title?.trim();
    if (!title) { notify('请填写事项内容', true); return; }
    return submitOnce(form, async () => {
      const token = state.token;
      const date = form.dataset.date;
      const previous = pendingWrites.get(form);
      const previousTodo = previous && JSON.parse(previous.body);
      const color = previousTodo?.date === date && previousTodo.title === title
        ? previousTodo.color : unusedTodoColor(new Set(todoDayColors(date).values()));
      try { await submitWrite(form,'/todos',{date,title,color}); }
      catch (error) {
        if (state.token === token) notify(error.status === 0 || error.status >= 500 ? '暂时无法确认事项是否已添加，请重试此操作' : error.message,true);
        return;
      }
      if (state.token !== token) return;
      form.reset();
      notify('事项已添加');
      await refreshAfterWrite('事项已添加', () => {
        state.todoDate = date; deferredTodoDate = ''; render(); refreshTodoDialog();
      });
    });
  }
  if (form.dataset.form === 'log-comment') {
    const content = v.content?.trim();
    if (!content) { notify('评论内容不能为空', true); return; }
    return submitOnce(form, async () => {
      const token = state.token;
      try {
        await submitWrite(form, `/logs/${encodeURIComponent(id)}/comments`, { content });
        if (state.token !== token) return;
        form.reset();
        delete state.logComments[id];
        notify('评论已发表');
        await loadLogComments(id);
      } catch (err) {
        if (state.token === token) notify(err.status === 0 || err.status >= 500 ? '暂时无法确认评论是否已发表，请重试' : err.message, true);
      }
    });
  }
  if (form.dataset.form === 'review') return submitOnce(form, () => save(async () => { await api(`/tasks/requests/${id}/review`, { method: 'POST', body: JSON.stringify({ approve: e.submitter.value === 'approve', reason: v.reason }) }); },'审核意见已保存，请在申请中查看最新进度'));
  if (form.dataset.form === 'withdraw-request') {
    return submitOnce(form, () => save(() => api(`/tasks/requests/${encodeURIComponent(id)}/withdraw`, {method:'POST'}), '申请已撤回'));
  }
});

modal.addEventListener('cancel', e => {
  if (['request','detail'].includes(modal.dataset.messages)) { e.preventDefault(); openMessages(); }
});
window.pandoraBack = () => {
  if (closeDatePicker()) return true;
  if (modal.open) {
    if (['request','detail'].includes(modal.dataset.messages)) openMessages();
    else close();
    return true;
  }
  if (state.route === 'calendar' && state.taskView === 'crm') {
    if (crm.back()) return true;
    crm.dismiss();
    state.taskView = state.prevTaskView || 'calendar';
    render();
    return true;
  }
  if (state.route === 'calendar' && state.taskView === 'directory' && state.directoryMember) {
    state.directoryMember = '';
    render();
    return true;
  }
  if (state.route !== 'dashboard') {
    state.route = 'dashboard';
    render();
    return true;
  }
  return false;
};
let refreshingWorkspace = false;
async function refreshWorkspace() {
  checkSystemDate();
  if (refreshingWorkspace || document.hidden || !state.token || !state.db) return;
  if (state.route === 'calendar' && state.taskView === 'calendar') {
    const years = new Set([state.calendarDate.slice(0,4), ...(state.calendarMode === 'month' ? [] : calendarDates('week', state.calendarDate).map(day=>day.slice(0,4)))]);
    for (const year of years) void loadCalendarMetadata(year);
  }
  refreshingWorkspace = true;
  const tagsBefore = JSON.stringify(state.db.tags);
  try {
    await loadWorkspace();
    await loadCalendarTasks(false);
    if (taskSearchActive()) void loadTaskSearch(state.taskSearch.page);
    if (state.route === 'calendar' && state.taskView === 'directory') void loadDirectory();
    // Keep form drafts and the reader's place while receiving updates.
    refreshView();
    if (modal.dataset.messages === 'list') { render(); openMessages(); }
    const field = modal.querySelector('[data-form="task"] .tag-choices');
    if (field && tagsBefore !== JSON.stringify(state.db.tags) && !field.querySelector('.tag-editor:not([hidden])')) {
      const selected = field.querySelector('input:checked')?.value || '';
      field.outerHTML = tagChoices('tagId',state.db.tags.some(t => t.id === selected) ? selected : '');
    }
  } catch { /* Retry on the next refresh; manual actions still report errors. */ }
  finally { refreshingWorkspace = false; }
}
setInterval(refreshWorkspace,30000);
document.addEventListener('visibilitychange',refreshWorkspace);
window.addEventListener('focus',refreshWorkspace);
window.addEventListener('pageshow',refreshWorkspace);
window.addEventListener('online',refreshWorkspace);
window.addEventListener('online',revokePendingSessions);
void revokePendingSessions();
root.addEventListener('focusout', () => { if (deferredRender) queueMicrotask(refreshView); });
modal.addEventListener('close', () => {
  if (modal.open || dragContext) return;
  if (deferredTodoDate && state.todoDate === deferredTodoDate) state.todoDate = dateKey();
  deferredTodoDate = '';
  checkSystemDate();
  if (deferredRender) refreshView();
});
checkSystemDate();
modal.addEventListener('keydown', e => {
  if (e.key === 'Enter' && e.target.closest('.tag-editor') && e.target.tagName === 'INPUT') {
    e.preventDefault(); const submit = modal.querySelector('[data-action="tag-save"]');
    if (submit && !submit.disabled) saveTag(submit.dataset.id);
  }
});

// 启动：有 token 则自动加载工作区。
if (state.token) loadWorkspace().then(render).catch(() => render());
else render();
