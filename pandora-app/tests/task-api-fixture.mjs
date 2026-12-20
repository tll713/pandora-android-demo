import {
  USERS, userById, isGlobal, isManager, canManageTask, canDeleteTask, canWorkOnTask,
  canReviewRequest
} from '../src/domain.js';

const enabled = user => user && user.enabled !== false;
const at = now => new Date(now).toISOString();

export function createFixtureWorkspace(now = new Date()) {
  return {
    tasks: [{id:'t1',title:'原始任务',detail:'初始说明',owners:['manager','lin'],creator:'manager',
      startAt:'2026-10-14T09:00',dueAt:'2026-10-15T18:30',priority:'high',status:'doing',
      createdAt:at(now),revision:1,deleted:false,history:[],tagId:''}],
    logs: [], requests: [], pins: {}, todos: [], announcements: [], highlights: [], notifications: [], tags: []
  };
}

export function allowedAssignees(actor) {
  if (!isManager(actor)) return [actor];
  return USERS.filter(user => enabled(user) && user.role !== 'ADMIN' && user.role !== '管理员'
    && (isGlobal(actor) || user.department === actor.department));
}

export function allowedReviewers(actor) {
  return USERS.filter(user => enabled(user) && user.id !== actor.id);
}

function directReviewers(actor) {
  const members = USERS.filter(user => enabled(user) && user.id !== actor.id);
  const same = predicate => members.filter(user => user.department === actor.department && predicate(user));
  const role = (...roles) => user => roles.includes(user.role);
  if (role('员工','EMPLOYEE')(actor)) {
    const leads = same(role('团队长','TEAM_LEAD'));
    return leads.length ? leads : same(role('部门主管','部门负责人','DEPT_MANAGER'));
  }
  if (role('团队长','TEAM_LEAD')(actor)) return same(role('部门主管','部门负责人','DEPT_MANAGER'));
  return members.filter(user => isGlobal(user));
}

export function requestTaskChange(db, actor, kind, values, taskId, now, reviewerIds) {
  if (!['create','edit','delete'].includes(kind)) throw new Error('未知变更类型');
  if (kind !== 'create' && !isManager(actor)) throw new Error('当前身份不能编辑或删除任务');
  const original = kind === 'create' ? null : db.tasks.find(task => task.id === taskId && !task.deleted);
  if (kind !== 'create' && !original) throw new Error('任务不存在');
  if (original && !canManageTask(actor, original)) throw new Error('没有修改这项任务的权限');
  if (kind === 'delete' && !canDeleteTask(actor, original)) throw new Error('只有任务负责人或管理员、创始人可以申请删除任务');
  if (original && db.requests.some(request => request.taskId === taskId && request.status === 'pending')) throw new Error('这项任务已有待审核变更');
  let reviewers;
  if (kind === 'create') {
    reviewers = directReviewers(actor).map(user => user.id);
    if (reviewers.length !== 1) throw new Error('无法确定唯一直属上级，请联系管理员检查组织设置');
  } else {
    if (!Array.isArray(reviewerIds) || !reviewerIds.length) throw new Error('请选择至少一位审核人');
    const allowed = new Set(allowedReviewers(actor).map(user => user.id));
    if (reviewerIds.some(id => typeof id !== 'string' || !allowed.has(id))) throw new Error('只能选择启用的成员，且不能选择申请人本人');
    reviewers = [...new Set(reviewerIds)].sort();
  }
  let after = null;
  if (kind !== 'delete') {
    if (!values?.title?.trim()) throw new Error('请填写任务名称');
    if (!Array.isArray(values.owners) || !values.owners.length) throw new Error('请选择负责人');
    const assignable = new Set(allowedAssignees(actor).map(user => user.id));
    if (values.owners.some(id => !assignable.has(id))) throw new Error('请选择管理范围内的负责人');
    if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(values.dueAt || '')) throw new Error('截止时间需精确到分钟');
    after = {...values, startAt:values.startAt || original?.startAt || values.dueAt};
  }
  const request = {id:`request-${db.requests.length + 1}`,kind,taskId:taskId || `task-${db.requests.length + 1}`,
    proposer:actor.id,status:'pending',after,before:original ? structuredClone(original) : null,
    expectedRevision:original?.revision || 0,createdAt:at(now),reviewers,reviews:[]};
  db.requests.push(request);
  return request;
}

export function reviewTaskChange(db, actor, requestId, approve, reason = '', now = new Date()) {
  const request = db.requests.find(item => item.id === requestId);
  if (!canReviewRequest(actor, request)) throw new Error('仅指定且尚未审核的审核人可处理待审申请，申请人不能自审');
  if (!approve && !reason?.trim()) throw new Error('请填写驳回原因');
  request.reviews.push({reviewer:actor.id,approve,reason:reason || '',at:at(now)});
  if (!approve) { request.status = 'rejected'; request.reason = reason; return request; }
  if (!request.reviewers.every(id => request.reviews.some(review => review.reviewer === id && review.approve))) return request;
  if (request.kind === 'create') {
    db.tasks.push({id:request.taskId,...request.after,creator:request.proposer,status:'todo',createdAt:request.createdAt,
      revision:1,deleted:false,history:[{actor:actor.id,at:at(now),text:'审核通过，任务创建生效'}]});
  } else {
    const task = db.tasks.find(item => item.id === request.taskId);
    if (task.revision !== request.expectedRevision) throw new Error('任务已发生变化，请驳回并重新申请');
    if (request.kind === 'edit') Object.assign(task, request.after);
    if (request.kind === 'delete') task.deleted = true;
    task.revision++;
    task.history.push({actor:actor.id,at:at(now),text:request.kind === 'delete' ? '任务删除审核通过，记录归档' : '任务编辑审核通过'});
  }
  request.status = 'approved'; request.reviewer = actor.id; request.reviewedAt = at(now);
  return request;
}

export function updateTaskDetail(db, actor, taskId, text, now = new Date()) {
  const task = db.tasks.find(item => item.id === taskId);
  if (!canWorkOnTask(actor, task)) throw new Error('只有任务负责人可以记录进展');
  if (task.status === 'done') throw new Error('任务已经完成');
  task.history.push({actor:actor.id,at:at(now),text});
  return task;
}

export function completeTask(db, actor, taskId, now = new Date()) {
  const task = db.tasks.find(item => item.id === taskId);
  if (!canWorkOnTask(actor, task)) throw new Error('只有任务负责人可以完成任务');
  if (task.status === 'done') throw new Error('任务已经完成');
  task.status = 'done'; task.completedAt = at(now);
  task.history.push({actor:actor.id,at:at(now),text:'标记任务完成'});
  return task;
}
