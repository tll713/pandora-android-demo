/* 潘多拉管理端 · 原生 HTML / CSS / JavaScript */
(() => {
  'use strict';
  const $ = id => document.getElementById(id);
  const esc = value => String(value ?? '').replace(/[&<>"']/g, ch => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[ch]));
  const paths = {
    highlights:'<rect x="3" y="3" width="7" height="7" rx="1"/><rect x="14" y="3" width="7" height="7" rx="1"/><rect x="3" y="14" width="7" height="7" rx="1"/><path d="M14 17h7m-3.5-3.5v7"/>',
    users:'<circle cx="9" cy="8" r="3"/><path d="M3 21v-3a6 6 0 0 1 12 0v3m1-16a3 3 0 0 1 0 6m2 4a5 5 0 0 1 3 5v1"/>',
    logs:'<path d="M6 3h9l5 5v13H6z M14 3v6h6 M9 14h9 M9 18h9"/>',
    plus:'<path d="M12 5v14M5 12h14"/>', search:'<circle cx="10.5" cy="10.5" r="6.5"/><path d="m16 16 5 5"/>',
    refresh:'<path d="M20 8a8 8 0 1 0 0 8M20 3v5h-5"/>',
    close:'<path d="m6 6 12 12M6 18 18 6"/>',
    logout:'<path d="M10 3H5v18h5m-1-9h12m-5-5 5 5-5 5"/>',
    menu:'<path d="M4 6h16M4 12h16M4 18h16"/>',
    info:'<circle cx="12" cy="12" r="9"/><path d="M12 11v6m0-10h.01"/>'
  };
  const icon = name => '<svg class="icon" viewBox="0 0 24 24" aria-hidden="true">'+(paths[name] || paths.info)+'</svg>';
  const roles = {ADMIN:'管理员',FOUNDER:'创始人',SHAREHOLDER:'股东',DEPT_MANAGER:'部门负责人',TEAM_LEAD:'团队长',EMPLOYEE:'员工'};
  const pages = {
    users:['组织与账号','ORGANIZATION & ACCOUNTS','管理公司成员、部门与账号'],
    logs:['系统日志','SYSTEM LOGS','按时间线查看全体成员在 App 里的每一步操作'],
    highlights:['十大内容','TOP TEN HIGHLIGHTS','录入与维护 App 首页的公司事项和派发任务']
  };
  const highlightKinds={company:'公司十大重要事项',dispatch:'公司十大派发任务'};
  const tokenKey = 'pandora.admin.token';
  const logoutKey = 'pandora.admin.logoutToken', pendingLogoutPrefix = 'pandora.admin.pendingLogout.';
  const state = {user:null,access:null,crmRange:null,expiringContracts:[],page:'users',data:null,filters:{},pages:{},loading:false,error:'',busy:false,session:0,load:0};
  let toastTimer, dialogContext=null, confirmCallback=null, slotDraft='';
  const tag = (text,color='') => '<span class="tag '+color+'">'+esc(text)+'</span>';
  const member = id => state.data?.users.find(u=>u.id===id);
  const action = (name,id,label,cls='row-link') => '<button type="button" class="'+cls+'" data-action="'+name+'" data-id="'+esc(id)+'">'+label+'</button>';
  function toast(message,error=false) {
    clearTimeout(toastTimer);
    $('toast').textContent=message; $('toast').className='toast'+(error?' error':''); $('toast').hidden=false;
    toastTimer=setTimeout(()=>$('toast').hidden=true,4000);
  }
  async function api(path,options={}) {
    const token=localStorage.getItem(tokenKey);
    const session=state.session, {download, ...request}=options;
    const multipart=request.body instanceof FormData;
    const headers={...(request.body && !multipart?{'Content-Type':'application/json'}:{}),...(token?{Authorization:'Bearer '+token}:{})};
    let response;
    try { response=await fetch('/api'+path,{...request,headers,body:multipart?request.body:request.body?JSON.stringify(request.body):undefined}); }
    catch { throw new Error('网络连接失败，请检查后重试'); }
    if (download && response.ok) {
      const blob=await response.blob();
      if(session!==state.session) throw new Error('登录状态已切换');
      return blob;
    }
    const text=await response.text();
    if(session!==state.session) throw new Error('登录状态已切换');
    let body; try { body=text?JSON.parse(text):{}; } catch { body={}; }
    if(response.status===401 && !path.endsWith('/login')) { logout(false); throw new Error('登录已过期，请重新登录'); }
    if(!response.ok) throw new Error(body.error || body.message || (response.status===403?'没有此操作的权限':'请求失败，请稍后重试'));
    return body;
  }
  let revoking=false;
  async function revokePendingSessions() {
    if(revoking) return;
    revoking=true;
    let confirmed=true;
    try {
      for(const key of Object.keys(localStorage).filter(key=>key.startsWith(pendingLogoutPrefix))) {
        try {
          const response=await fetch('/api/auth/logout',{
            method:'POST',headers:{'Content-Type':'application/json'},
            body:JSON.stringify({logoutToken:localStorage.getItem(key)}),signal:AbortSignal.timeout(8000)
          });
          if(response.ok || response.status===400) localStorage.removeItem(key);
          else confirmed=false;
        } catch { confirmed=false; }
      }
      return confirmed;
    } finally { revoking=false; }
  }
  function logout(notify=true) {
    const token=localStorage.getItem(logoutKey);
    if(notify && token) localStorage.setItem(pendingLogoutPrefix+token,token);
    state.session++; state.load++; state.user=null; state.access=null; state.crmRange=null; state.expiringContracts=[]; state.data=null; state.filters={}; state.pages={}; state.error=''; state.loading=false;
    localStorage.removeItem(tokenKey);
    localStorage.removeItem(logoutKey);
    $('detail-dialog').close(); $('confirm-dialog').close();
    $('app-view').hidden=true; $('login-view').hidden=false; $('boot-state').hidden=true;
    $('login-form').elements.password.value='';
    if(notify) {
      toast(token?'已退出本机，正在确认服务端退出':'已退出登录');
      if(token) void revokePendingSessions().then(confirmed=>{
        if(!state.user) toast(confirmed?'已退出登录':'已退出本机，联网后将确认服务端退出');
      });
    }
  }
  window.addEventListener('online',revokePendingSessions);
  void revokePendingSessions();
  async function enter(user) {
    const management=['ADMIN','FOUNDER'].includes(user.role);
    const access=management?{management:true,managementRead:true,managementWrite:true,assignJobs:user.role==='ADMIN',jobs:[]}:await api('/crm/access');
    if(!access.management && !access.managementRead && !access.jobs.length) {
      logout(false); throw new Error('当前账号未获授权访问管理端');
    }
    state.access=access;
    clearTimeout(toastTimer); $('toast').hidden=true;
    state.user=user; state.session++;
    $('side-name').textContent=user.name; $('side-role').textContent=((access.management || access.managementRead) ? roles[user.role] : access.jobs.map(crm.roleLabel).join(' · ')); $('side-avatar').textContent=user.name?.slice(-1)||'管';
    $('logout-btn').innerHTML=icon('logout');
    document.querySelectorAll('.mobile-menu').forEach(b=>b.innerHTML=icon('menu'));
    $('detail-dialog').querySelector('[data-action="close-dialog"]').innerHTML=icon('close');
    $('refresh-btn').innerHTML=icon('refresh')+'刷新';
    $('today-label').textContent=new Intl.DateTimeFormat('zh-CN',{month:'long',day:'numeric',weekday:'long'}).format(new Date());
    $('login-view').hidden=true; $('app-view').hidden=false; $('boot-state').hidden=true;
    void refreshContractReminder();
    await navigate(location.hash.slice(1),true);
  }
  async function refreshContractReminder() {
    if(!state.user || !crm.canOpen('staff')) { state.expiringContracts=[]; return; }
    const session=state.session;
    try {
      const list=await api('/crm/contracts/expiring');
      if(session!==state.session) return;
      state.expiringContracts=Array.isArray(list)?list:[];
      if(!state.loading && state.data) render();
    } catch { /* Non-blocking reminder banner. */ }
  }
  async function reload() {
    if(!state.user) return;
    const session=state.session, load=++state.load, page=state.page;
    state.loading=true; state.error=''; render();
    $('refresh-btn').disabled=true;
    try {
      let data;
      if(crm.isPage(page)) {
        data=await crm.load(page);
      } else if(page==='logs') {
        const f=filters();
        const query=new URLSearchParams({page:state.pages.logs || 1});
        if(f.from) query.set('from',f.from);
        if(f.to) query.set('to',f.to);
        if(f.actor) query.set('actor',f.actor);
        if(f.q) query.set('keyword',f.q.trim());
        for(const operation of operationGroups[f.group] || []) query.append('actions',operation);
        const [users,report]=await Promise.all([api('/admin/users'),api('/admin/operations/search?'+query)]);
        data={users,operations:report.items,report};
        if(session===state.session && load===state.load) state.pages.logs=report.page;
      } else {
        const [users,highlights,tasks,operations]=await Promise.all([
          api('/admin/users'),api('/admin/highlights'),api('/admin/tasks'),api('/admin/operations')
        ]);
        data={users,highlights,tasks,operations};
      }
      if(session!==state.session || load!==state.load) return;
      state.data=data;
      $('refresh-time').textContent='更新于 '+new Intl.DateTimeFormat('zh-CN',{hour:'2-digit',minute:'2-digit',hour12:false}).format(new Date());
    } catch(error) { if(session===state.session && load===state.load) state.error=error.message; }
    finally {
      if(session===state.session && load===state.load) {state.loading=false;$('refresh-btn').disabled=false;render();}
    }
  }
  function availablePages() {
    const legacy=(state.access?.managementWrite ?? state.access?.management)?Object.entries(pages):[];
    return [...legacy,...Object.entries(crm.pages).filter(([page])=>crm.canOpen(page))];
  }
  function navigate(page,updateHash=true) {
    const allowed=availablePages();
    if(!allowed.some(([key])=>key===page)) {
      page=allowed[0][0];
      history.replaceState(null,'','#'+page);
    }
    const newData=!state.data || (state.page!==page &&
      (crm.isPage(state.page) || crm.isPage(page) || state.page==='logs' || page==='logs'));
    state.page=page;
    if(updateHash && location.hash!=='#'+page) history.pushState(null,'','#'+page);
    $('app-view').classList.remove('menu-open');
    if(newData) {
      state.data=null;
      return reload();
    }
    render();
  }
  window.addEventListener('hashchange',()=>{if(state.user) navigate(location.hash.slice(1),false);});
  window.addEventListener('popstate',()=>{if(state.user) navigate(location.hash.slice(1),false);});
  function nav() {
    $('navigation').innerHTML=availablePages().map(([key,value])=>
      '<a class="nav-item '+(state.page===key?'active':'')+'" href="#'+key+'" '+(state.page===key?'aria-current="page"':'')+'>'+icon(key)+value[0]+'</a>'
    ).join('');
  }
  function render() {
    if(!state.user) return;
    nav();
    const meta=pages[state.page] || crm.pages[state.page];
    $('breadcrumb-title').textContent=meta[0]; $('page-title').textContent=meta[0]; $('page-kicker').textContent=meta[1]; $('page-description').textContent=meta[2];
    const primary=$('primary-action');
    const primaryMap={users:['new-user','添加成员'],highlights:['new-highlight','录入十大内容']};
    const next=primaryMap[state.page] || crm.primary(state.page);
    primary.hidden=!next || (state.page==='users' && state.user.role!=='ADMIN');
    primary.disabled=state.loading || !!state.error || !state.data;
    if(next) {primary.dataset.action=next[0];primary.innerHTML=icon('plus')+next[1];}
    if(state.loading) {$('page-content').innerHTML='<div class="loading-state"><span class="spinner"></span>正在加载管理数据…</div>';return;}
    if(state.error) {$('page-content').innerHTML='<section class="panel">'+empty('数据加载失败',state.error,'refresh','重新加载')+'</section>';return;}
    if(!state.data) return;
    const reminder = state.expiringContracts.length && state.page!=='staff' && crm.canOpen('staff')
      ? '<div class="section-note" role="status">'+icon('info')+'有 <strong>'+state.expiringContracts.length+'</strong> 份员工劳动合同将在 30 天内到期。'+action('go-staff','','前往员工档案处理','row-link')+'</div>' : '';
    $('page-content').innerHTML=reminder+(crm.isPage(state.page)?crm.render(state.page):({users:usersPage,logs:logsPage,highlights:highlightsPage})[state.page]());
  }
  function empty(title='暂无匹配结果',description='试试调整筛选条件，或稍后再来查看。',button='',label='') {
    return '<div class="empty-state"><div class="empty-icon">'+icon(state.page)+'</div><h3>'+esc(title)+'</h3><p>'+esc(description)+'</p>'+(button?action(button,'',esc(label),'btn'):'')+'</div>';
  }
  function filters() {return state.filters[state.page] ||= {};}
  function selectFilter(name,label,options) {
    const value=filters()[name]||'';
    return '<label>'+label+'<select name="'+name+'" data-filter="'+name+'"><option value="">全部'+label+'</option>'+options.map(([v,text])=>'<option value="'+esc(v)+'" '+(value===v?'selected':'')+'>'+esc(text)+'</option>').join('')+'</select></label>';
  }
  function toolbar(extra='') {
    const liveSearch = state.page==='users' || crm.isPage(state.page);
    return '<form class="toolbar" id="filter-form"><label class="search-field">关键词<div class="search-wrap">'+icon('search')+'<input type="search" name="q" aria-label="关键词" placeholder="输入关键词搜索" value="'+esc(filters().q||'')+'"></div></label>'+extra+(liveSearch?'':'<button class="btn" type="submit">搜索</button>')+action('reset-filters','','重置','btn text')+'</form>';
  }
  function searchMatch(text) {const q=(filters().q||'').toLowerCase().trim();return !q || String(text||'').toLowerCase().includes(q);}
  function paginated(list, report) {
    const pageSize=report?.size || 10;
    const total=report?.total ?? list.length, count=Math.max(1,Math.ceil(total/pageSize)), page=Math.min(state.pages[state.page]||1,count);
    state.pages[state.page]=page;
    const start=(page-1)*pageSize;
    let numbers=[...new Set([1,page-1,page,page+1,count].filter(n=>n>0&&n<=count))].sort((a,b)=>a-b), last=0;
    const buttons=numbers.map(n=>{const dots=n-last>1?'<span>…</span>':'';last=n;return dots+action('page',n,String(n),'btn '+(n===page?'current':''));}).join('');
    return {items:report ? list : list.slice(start,start+pageSize),footer:'<div class="pagination"><span>共 '+total+' 条'+(total?' · 显示 '+(start+1)+'–'+Math.min(start+pageSize,total)+' 条':'')+'</span><div class="page-buttons"><button class="btn" data-action="page" data-id="'+(page-1)+'" '+(page===1?'disabled':'')+'>上一页</button>'+buttons+'<button class="btn" data-action="page" data-id="'+(page+1)+'" '+(page===count?'disabled':'')+'>下一页</button></div></div>'};
  }
  function table(title,headers,rows,total,footer) {
    return '<section class="panel"><div class="table-top"><h2>'+title+'</h2><span>'+total+' 条记录</span></div>'+(rows.length?'<div class="table-wrap"><table><thead><tr>'+headers.map(h=>'<th scope="col">'+h+'</th>').join('')+'</tr></thead><tbody>'+rows.map(row=>'<tr>'+row+'</tr>').join('')+'</tbody></table></div>':empty())+footer+'</section>';
  }
  const cell = text => '<td>'+text+'</td>';
  function usersPage() {
    const f=filters(), departments=[...new Set(state.data.users.map(u=>u.department))].sort();
    const list=state.data.users.filter(u=>searchMatch(u.name+' '+(u.phone||'')+' '+u.department)&&(!f.department||u.department===f.department)&&(!f.role||u.role===f.role)&&(!f.enabled||(u.enabled!==false)===(f.enabled==='yes'))).sort((a,b)=>a.name.localeCompare(b.name,'zh-CN'));
    const p=paginated(list);
    return '<div class="section-note">'+icon('info')+(state.user.role==='ADMIN'?'管理员可维护普通成员账号；管理员与创始人账号受保护。':'你可以查看全体成员；账号创建、编辑和密码重置由管理员维护。')+'</div>'+
      toolbar(selectFilter('department','部门',departments.map(d=>[d,d]))+selectFilter('role','角色',Object.entries(roles))+selectFilter('enabled','账号状态',[['yes','正常'],['no','已停用']]))+
      table('团队成员',['成员','手机号','部门','角色','账号状态','操作'],p.items.map(u=>cell('<div class="member-cell"><span class="avatar">'+esc(u.name.slice(-1))+'</span><strong>'+esc(u.name)+'</strong></div>')+cell(esc(u.phone||'未填写，可用姓名登录'))+cell(esc(u.department))+cell(tag(roles[u.role],u.role==='ADMIN'?'purple':u.role==='FOUNDER'?'amber':'green'))+cell(tag(u.enabled===false?'已停用':'正常',u.enabled===false?'':'green'))+cell(state.user.role==='ADMIN'&&!['ADMIN','FOUNDER'].includes(u.role)?'<div class="row-actions">'+action('edit-user',u.id,'编辑')+action('reset-password',u.id,'重置密码')+action('crm-roles',u.id,'岗位权限')+'</div>':'<span class="cell-sub">'+(['ADMIN','FOUNDER'].includes(u.role)?'受保护账号':'仅管理员可维护')+'</span>')),list.length,p.footer);
  }
  const operationGroups = {
    '登录':['登录'],
    '日志':['写工作日志','编辑工作日志','评价日志'],
    '任务':['提交任务申请','通过任务申请','驳回任务申请','撤回任务申请','记录任务进展','完成任务','关注任务','取消关注任务'],
    '每日事项':['新增每日事项','完成每日事项','恢复每日事项','移动每日事项','撤销事项改期','修改事项颜色','删除每日事项'],
    '账号':['创建成员','编辑成员','重置密码','修改密码','分配CRM岗位'],
    '十大内容':['新增十大内容','编辑十大内容','删除十大内容'],
    '客户与业务':['导入商城表格','Web导入商城表格','新建客户档案','编辑客户档案','合并客户档案','新增会员资格','更新会员资格','新增会员权益','核销会员权益','更新核销状态','撤销权益核销','新建业务记录','更新业务记录','删除业务记录','调整业务参与人','商城同步','重试商城同步'],
    '财务与人事':['登记营收记录','更新营收记录','删除营收记录','维护员工档案','登记劳动合同','更新劳动合同','续签劳动合同','删除劳动合同','上传合同附件','上传合同补充附件']
  };
  const operationColor = action => action==='评价日志'?'purple':action==='完成任务'?'green':operationGroups['任务'].includes(action)?'amber':operationGroups['日志'].includes(action)?'blue':'';
  const clockOf = value => String(value||'').replace('T',' ').slice(5,16);
  function logsPage() {
    const f=filters();
    const {report,operations}=state.data;
    const p=paginated(operations,report);
    const dateFilters='<label>开始日期<input name="from" type="date" value="'+esc(f.from||'')+'"></label>'+
      '<label>结束日期<input name="to" type="date" value="'+esc(f.to||'')+'"></label>';
    return '<div class="section-note">'+icon('info')+'系统日志记录全体成员在 App 里的所有操作：登录、写日志、评价日志、任务进展与完成、任务申请审核、每日事项和账号操作，按时间倒序排列。</div>'+
      '<div class="highlight-summary"><div><span>今日操作</span><strong>'+report.today+'</strong><small>全体 · 北京时间</small></div><div><span>近 7 天</span><strong>'+report.week+'</strong><small>全体 · 北京时间</small></div><div><span>操作成员</span><strong>'+report.actors+'</strong><small>当前筛选范围</small></div></div>'+
      toolbar(dateFilters+selectFilter('group','操作类型',Object.keys(operationGroups).map(k=>[k,k]))+selectFilter('actor','成员',state.data.users.map(u=>[u.id,u.name])))+
      table('操作流水',['时间','成员','操作','对象','摘要',''],p.items.map(o=>cell('<span class="cell-sub ops-time">'+esc(clockOf(o.at))+'</span>')+cell('<div class="member-cell"><span class="avatar">'+esc((o.actorName||'?').slice(-1))+'</span><strong>'+esc(o.actorName)+'</strong></div>')+cell(tag(esc(o.action),operationColor(o.action)))+cell(esc(o.target||'-'))+cell('<div class="cell-sub">'+esc(o.summary||'-')+'</div>')+cell('<div class="row-actions">'+action('operation-detail',o.id,'查看')+'</div>')),report.total,p.footer);
  }
  function operationDetail(id) {
    const o=(state.data.operations||[]).find(x=>String(x.id)===String(id));
    if(!o) return toast('记录不存在，请刷新数据',true);
    openDialog(o.action,detailGrid([['操作人',o.actorName],['操作类型',o.action],['操作对象',o.target||'无'],['时间',String(o.at||'').replace('T',' ').slice(0,19)]])+'<section class="detail-section"><h3>操作摘要</h3><div class="prose">'+esc(o.summary||'无')+'</div></section>','OPERATION');
  }
  const boardKinds=[
    ['company','事件纪','App 首页「事件纪」按 01—10 顺序展示公司重要事项'],
    ['dispatch','公司派发任务','关联已审核生效的任务，按 01—10 顺序展示']
  ];
  function highlightsPage() {
    const card=(kind,position)=>{
      const h=state.data.highlights.find(x=>x.kind===kind&&x.position===position);
      const no=String(position).padStart(2,'0');
      if(!h) return '<button class="slot-card is-empty" data-action="fill-slot" data-slot="'+kind+':'+position+'"><span class="slot-no">'+no+'</span><span class="slot-empty-text">＋ 录入第 '+position+' 项</span></button>';
      const task=h.taskId?state.data.tasks.find(t=>t.id===h.taskId):null;
      return '<article class="slot-card'+(h.enabled?'':' is-off')+'"><span class="slot-no">'+no+'</span><button class="slot-title" data-action="highlight-detail" data-id="'+esc(h.id)+'">'+esc(h.title)+'</button><p class="slot-text">'+esc(h.content.slice(0,64))+(h.content.length>64?'…':'')+'</p>'+(kind==='dispatch'&&task?'<small class="slot-task">关联任务：'+esc(task.title)+'</small>':'')+'<div class="slot-foot">'+tag(h.enabled?'已发布':'已停用',h.enabled?'green':'')+'<span class="slot-actions">'+action('edit-highlight',h.id,'编辑')+action('toggle-highlight',h.id,h.enabled?'停用':'发布')+action('delete-highlight',h.id,'删除','row-link danger')+'</span></div></article>';
    };
    const board=kind=>'<div class="slot-board">'+Array.from({length:10},(_,i)=>card(kind,i+1)).join('')+'</div>';
    const count=kind=>state.data.highlights.filter(h=>h.kind===kind&&h.enabled).length;
    return '<div class="section-note">'+icon('info')+'这里维护的内容与 App 端一一对应：App 首页「事件纪」展示公司重要事项的第 01—10 项，顺序与下方编号一致。</div>'+
      '<div class="highlight-summary">'+boardKinds.map(([kind,label])=>'<div><span>'+label+'</span><strong>'+count(kind)+'</strong><small>已发布 / 10</small></div>').join('')+'</div>'+
      boardKinds.map(([kind,label,desc])=>'<section class="panel board-panel"><div class="table-top"><h2>'+label+'</h2><span>'+desc+'</span></div>'+board(kind)+'</section>').join('');
  }
  function highlightDetail(id) {
    const h=state.data.highlights.find(h=>h.id===id); if(!h) return;
    const task=state.data.tasks.find(t=>t.id===h.taskId);
    openDialog(h.title,detailGrid([['板块',highlightKinds[h.kind]],['展示位置','第 '+h.position+' 项'],['展示对象',h.kind==='dispatch'?'关联任务的可见成员':'全体成员'],['状态',h.enabled?'已发布':'已停用']])+'<section class="detail-section"><div class="prose">'+esc(h.content)+'</div></section>'+(h.taskId?'<section class="detail-section"><h3>关联派发任务</h3><div class="prose">'+esc(task?task.title+'\n截止：'+task.dueAt.replace('T',' ')+'\n负责人：'+(task.ownerNames||task.owners?.map(id=>member(id)?.name||id)||[]).join('、'):'任务已归档，App 不再展示此派发项')+'</div></section>':'')+'<div class="detail-actions">'+action('edit-highlight',h.id,'编辑内容','btn primary')+'</div>','TOP TEN');
  }
  function highlightForm(id='') {
    const draft=slotDraft?slotDraft.split(':'):null; slotDraft='';
    const h=state.data.highlights.find(h=>h.id===id);
    const kind=h?.kind||draft?.[0]||filters().kind||'company';
    const occupied=state.data.highlights.filter(x=>x.kind===kind).map(x=>x.position);
    const position=h?.position||Number(draft?.[1])||Array.from({length:10},(_,i)=>i+1).find(n=>!occupied.includes(n))||1;
    openDialog(h?'编辑十大内容':'录入十大内容','<form id="highlight-form"><div class="form-grid"><label>所属板块<select name="kind">'+Object.entries(highlightKinds).map(([k,label])=>'<option value="'+k+'" '+(kind===k?'selected':'')+'>'+label+'</option>').join('')+'</select></label><label>展示位置<select name="position">'+Array.from({length:10},(_,i)=>'<option value="'+(i+1)+'" '+(position===i+1?'selected':'')+'>第 '+(i+1)+' 项</option>').join('')+'</select></label><label class="full" data-highlight-task>关联派发任务<select name="taskId"><option value="">请选择已生效任务</option>'+state.data.tasks.map(t=>'<option value="'+esc(t.id)+'" '+(h?.taskId===t.id?'selected':'')+'>'+esc(t.title)+'</option>').join('')+'</select><small class="form-hint">任务本身的创建、修改仍需在 App 提交申请并审核。</small></label><label class="full">展示标题<input name="title" required maxlength="120" value="'+esc(h?.title||'')+'" placeholder="输入首页展示标题"></label><label class="full">详细内容<textarea name="content" required maxlength="20000" rows="8" placeholder="输入具体事务、工作安排或注意事项">'+esc(h?.content||'')+'</textarea></label><label class="check-label full"><input type="checkbox" name="enabled" '+(h?.enabled!==false?'checked':'')+'>发布到 App 首页</label><p class="form-hint full">每个板块的展示位置不可重复。保存后 App 刷新即可看到最新内容。</p></div>'+formActions(h?'保存修改':'保存内容')+'</form>','TOP TEN EDIT',{type:'highlight-form',id});
    updateHighlightFields();
  }
  function updateHighlightFields() {
    const form=$('highlight-form'); if(!form) return;
    const visible=form.elements.kind.value==='dispatch', label=form.querySelector('[data-highlight-task]');
    label.hidden=!visible; form.elements.taskId.disabled=!visible; form.elements.taskId.required=visible;
  }
  function openDialog(title,body,kicker='DETAIL',context=null) {
    dialogContext=context;
    $('dialog-title').textContent=title; $('dialog-kicker').textContent=kicker; $('dialog-content').innerHTML=body;
    if(!$('detail-dialog').open) $('detail-dialog').showModal();
    $('detail-dialog').scrollTop=0;
  }
  function inlineError() {return '<p class="inline-error" id="form-error" role="alert" hidden></p>';}
  function formActions(label) {return inlineError()+'<div class="form-actions"><button type="button" class="btn" data-action="close-dialog">取消</button><button type="submit" class="btn primary">'+label+'</button></div>';}
  function detailGrid(entries) {return '<dl class="detail-grid">'+entries.map(([k,v])=>'<div><dt>'+esc(k)+'</dt><dd>'+esc(v)+'</dd></div>').join('')+'</dl>';}
  function userForm(id='') {
    if(state.user.role!=='ADMIN') return toast('只有管理员可以维护账号',true);
    const u=member(id);
    if(id&&(!u||['ADMIN','FOUNDER'].includes(u.role))) return toast('此账号受保护，不能在此修改',true);
    openDialog(u?'编辑成员':'添加成员','<form id="user-form"><div class="form-grid"><label>姓名<input name="name" required maxlength="30" pattern="[\\u4e00-\\u9fffA-Za-z· .\'’-]+" title="姓名只能包含中文、英文字母、空格和姓名间隔点" value="'+esc(u?.name||'')+'" placeholder="请输入姓名"></label><label>手机号<input type="tel" name="phone" required maxlength="24" value="'+esc(u?.phone||'')+'" autocomplete="tel" placeholder="用于手机号登录"></label><label>性别<select name="gender"><option value="">'+(u?.gender==='其他'?'保留原值':'未填写')+'</option>'+['男','女'].map(g=>'<option '+(u?.gender===g?'selected':'')+'>'+g+'</option>').join('')+'</select></label><label>身份证号<input name="idNumber" maxlength="18" pattern="[0-9]{17}[0-9Xx]" value="'+esc(u?.idNumber||'')+'" placeholder="选填，18 位"></label><label>部门<input name="department" required maxlength="40" value="'+esc(u?.department||'')+'" list="department-options" placeholder="输入或选择部门"><datalist id="department-options">'+[...new Set(state.data.users.map(u=>u.department))].map(d=>'<option value="'+esc(d)+'">').join('')+'</datalist></label><label>角色<select name="role">'+['EMPLOYEE','TEAM_LEAD','DEPT_MANAGER','SHAREHOLDER'].map(r=>'<option value="'+r+'" '+(u?.role===r?'selected':'')+'>'+roles[r]+'</option>').join('')+'</select></label>'+
      (u?'<label>直属审核人<select name="directReviewerId"></select></label><label class="check-label full"><input type="checkbox" name="enabled" '+(u.enabled!==false?'checked':'')+'>启用此账号</label><p class="form-hint full">选择直属审核人后，新建任务申请交由该成员审核。选择自动判断时，系统继续按组织关系查找唯一审核人。</p>':'<p class="form-hint full">成员可用手机号或姓名登录。创建时自动生成 18 位强密码，只在创建成功后展示一次，请妥善交付给本人。</p>')+'</div>'+formActions(u?'保存修改':'创建成员')+'</form>','TEAM MEMBER',{type:'user-form',id});
    if(u) updateReviewerOptions($('user-form'),u,u.directReviewerId);
  }
  function updateReviewerOptions(form, member, selected=form.elements.directReviewerId?.value) {
    const field=form.elements.directReviewerId;
    if(!field) return;
    const role=form.elements.role.value, department=form.elements.department.value.trim();
    const candidates=state.data.users.filter(user=> {
      if(user.id===member.id || user.enabled===false || !user.department || user.department==='待分配') return false;
      if(role==='DEPT_MANAGER') return ['ADMIN','FOUNDER'].includes(user.role);
      return user.department===department &&
        (user.role==='DEPT_MANAGER' || (role==='EMPLOYEE' && user.role==='TEAM_LEAD'));
    });
    field.replaceChildren(new Option('自动判断',''));
    for(const user of candidates) field.add(new Option(user.name+' · '+roles[user.role],user.id));
    if(selected && !candidates.some(user=>user.id===selected)) {
      field.add(new Option((state.data.users.find(user=>user.id===selected)?.name || '当前审核人')+'（不可用）',selected));
    }
    field.value=selected || '';
  }
  function passwordForm(id) {
    const u=member(id);
    if(state.user.role!=='ADMIN'||!u||['ADMIN','FOUNDER'].includes(u.role)) return toast('无法重置此账号的密码',true);
    openDialog('重置密码',detailGrid([['成员',u.name],['手机号',u.phone||'未填写，可用姓名登录']])+'<form id="password-form"><div class="form-grid"><label class="full">新密码<input type="password" name="password" autocomplete="new-password" minlength="8" maxlength="64" required placeholder="设置 8～64 位新密码"></label><label class="full">确认新密码<input type="password" name="confirmPassword" autocomplete="new-password" minlength="8" maxlength="64" required placeholder="再次输入新密码"></label><p class="form-hint full">密码重置成功后，该成员的原登录状态将立即失效。</p></div>'+formActions('确认重置密码')+'</form>','ACCOUNT SECURITY',{type:'password-form',id});
  }
  function confirmAction(title,description,callback,danger=false) {
    $('confirm-title').textContent=title; $('confirm-description').textContent=description;
    $('confirm-submit').className='btn '+(danger?'danger':'primary');
    $('confirm-submit').textContent=danger?'确认操作':'确认通过';
    confirmCallback=callback; $('confirm-dialog').showModal();
  }
  function showFormError(error) {
    const el=$('form-error');
    if(el) {el.textContent=error.message;el.hidden=false;el.scrollIntoView({block:'nearest'});}
    toast(error.message,true);
  }
  async function mutate(operation,message,onSuccess) {
    if(state.busy) return;
    state.busy=true;
    const session=state.session;
    const controls=[...document.querySelectorAll('dialog button,dialog input,dialog textarea,dialog select')];
    const disabled=controls.map(el=>el.disabled);
    controls.forEach(el=>el.disabled=true);
    try {
      const result=await operation();
      if(session!==state.session) return;
      $('confirm-dialog').close(); $('detail-dialog').close(); dialogContext=null; confirmCallback=null;
      toast(message); await reload();
      if(session===state.session) onSuccess?.(result);
    } catch(error) {if(session===state.session) showFormError(error);}
    finally {state.busy=false;controls.forEach((el,i)=>el.disabled=disabled[i]);}
  }
  const isServerPaged = page => page==='logs' || (crm.isServerPaged?.(page) === true);
  let searchReloadTimer = null;
  function resetFilters() {state.filters[state.page]={};state.pages[state.page]=1;if(isServerPaged(state.page)) return void reload();render();}
  document.addEventListener('click',event=>{
    const navLink=event.target.closest('#navigation a');
    if(navLink) {event.preventDefault();navigate(navLink.hash.slice(1));return;}
    const button=event.target.closest('[data-action]');
    if(!button||button.disabled||state.busy) return;
    const name=button.dataset.action,id=button.dataset.id;
    try {
      if(name==='logout') return logout();
      if(name==='menu') return $('app-view').classList.toggle('menu-open');
      if(name==='close-dialog') return $('detail-dialog').close();
      if(name==='cancel-confirm') return $('confirm-dialog').close();
      if(name==='refresh') return void reload();
      if(name==='page') {state.pages[state.page]=Number(id);if(isServerPaged(state.page)) return void reload();render();return;}
      if(name==='reset-filters') return resetFilters();
      if(name.startsWith('go-')) return navigate(name.slice(3));
      if(!state.data) return;
      if(name.startsWith('crm-')) return crm.handle(name,id,dialogContext);
      if(name==='new-user') return userForm();
      if(name==='new-highlight') {slotDraft=button.dataset.slot||filters().slot||'';return highlightForm();}
      if(name==='fill-slot') {slotDraft=button.dataset.slot||'';return highlightForm();}
      if(name==='edit-highlight') return highlightForm(id);
      if(name==='highlight-detail') return highlightDetail(id);
      if(name==='toggle-highlight') {
        const h=state.data.highlights.find(h=>h.id===id);
        return void mutate(()=>api('/admin/highlights/'+encodeURIComponent(id),{method:'PUT',body:{...h,enabled:!h.enabled}}),h.enabled?'内容已停用':'内容已发布');
      }
      if(name==='delete-highlight') {
        const h=state.data.highlights.find(h=>h.id===id);
        return confirmAction('删除这项内容？','“'+h.title+'”将从十大展示项中移除，关联任务仍可在任务视图查看。',()=>mutate(()=>api('/admin/highlights/'+encodeURIComponent(id),{method:'DELETE'}),'内容已删除'),true);
      }
      if(name==='edit-user') return userForm(id);
      if(name==='reset-password') return passwordForm(id);
      if(name==='operation-detail') return operationDetail(id);
    } catch(error) {toast(error.message,true);}
  });
  // Clicking outside the sidebar dismisses the compact navigation.
  document.addEventListener('click',event=>{
    if(!event.target.closest('.sidebar,.mobile-menu')) $('app-view').classList.remove('menu-open');
  });
  document.addEventListener('change',event=>{
    if(event.target.matches('#user-form [name="role"],#user-form [name="department"]') && dialogContext?.id) {
      updateReviewerOptions(event.target.form,member(dialogContext.id));
    }
    if(event.target.matches('#highlight-form [name="kind"]')) return updateHighlightFields();
    if(event.target.matches('#highlight-form [name="taskId"]')) {
      const task=state.data.tasks.find(t=>t.id===event.target.value), form=$('highlight-form');
      if(task) {if(!form.elements.title.value) form.elements.title.value=task.title;if(!form.elements.content.value) form.elements.content.value=task.detail||task.title;}
      return;
    }
    if(!event.target.matches('#filter-form [data-filter]')) return;
    applyFilters($('filter-form'));
  });
  function updateAccountSearch(event) {
    const input=event.target;
    if(!(state.page==='users' || crm.isPage(state.page)) || event.isComposing || !input.matches?.('#filter-form [name="q"]')) return;
    const start=input.selectionStart,end=input.selectionEnd;
    if (isServerPaged(state.page)) {
      const data=Object.fromEntries(new FormData(input.form));
      state.filters[state.page]=data;state.pages[state.page]=1;
      clearTimeout(searchReloadTimer);
      searchReloadTimer=setTimeout(()=>void reload(),250);
      return;
    }
    applyFilters(input.form);
    const next=$('filter-form')?.elements?.q;
    if(next) { next.focus({preventScroll:true}); if(start!==null) next.setSelectionRange(start,end); }
  }
  document.addEventListener('input',updateAccountSearch);
  document.addEventListener('compositionend',updateAccountSearch);
  function applyFilters(form) {
    const data=Object.fromEntries(new FormData(form));
    if(data.from&&data.to&&data.from>data.to) return toast('开始日期不能晚于结束日期',true);
    state.filters[state.page]=data;state.pages[state.page]=1;
    if(isServerPaged(state.page)) return void reload();
    render();
  }
  document.addEventListener('submit',event=>{
    const form=event.target;
    if(!['login-form','filter-form','user-form','password-form','highlight-form','crm-form','crm-revenue-range','crm-staff-range','crm-store-upload','confirm-form'].includes(form.id)) return;
    event.preventDefault();
    if(form.id==='login-form') return;
    if(state.busy) return;
    if(form.id==='filter-form') return applyFilters(form);
    if(form.id==='confirm-form') return void confirmCallback?.();
    if(form.id==='crm-form') return void dialogContext?.submit(form);
    if(form.id==='crm-staff-range' || form.id==='crm-store-upload') return void crm.submit?.(form,dialogContext);
    if(form.id==='crm-revenue-range') {
      const range=Object.fromEntries(new FormData(form));
      if(range.from>range.to) return toast('开始日期不能晚于结束日期',true);
      state.crmRange=range;
      state.pages.revenue=1;
      return void reload();
    }
    const data=Object.fromEntries(new FormData(form)),id=dialogContext?.id;
    try {
      if(form.id==='highlight-form') {
        const body={kind:data.kind,position:Number(data.position),taskId:data.taskId||null,title:data.title.trim(),content:data.content.trim(),enabled:data.enabled==='on'};
        return void mutate(()=>api('/admin/highlights'+(id?'/'+encodeURIComponent(id):''),{method:id?'PUT':'POST',body}),id?'十大内容已更新':'十大内容已保存');
      }
      if(form.id==='user-form') {
        if(!/^[\p{L}\p{M}]+(?:[ ·.'’-][\p{L}\p{M}]+)*$/u.test(data.name.trim())) throw new Error('姓名只能包含中文、英文字母、空格和姓名间隔点，不能包含表情或特殊符号');
        const gender=data.gender || (member(id)?.gender==='其他'?'其他':'');
        const body={name:data.name.trim(),phone:data.phone.trim(),gender,idNumber:data.idNumber.trim(),department:data.department.trim(),role:data.role,enabled:data.enabled==='on'};
        if(id) body.directReviewerId=data.directReviewerId;
        return void mutate(()=>api('/admin/users'+(id?'/'+encodeURIComponent(id):''),{method:id?'PUT':'POST',body}).catch(err=>{
          if(id && !body.enabled && /CRM 客户/.test(err.message)) {
            confirmAction('确认强制停用成员？',err.message,()=>mutate(()=>api('/admin/users/'+encodeURIComponent(id),{method:'PUT',body:{...body,forceDisable:true}}),'成员已停用，请尽快在 App 改派名下客户'),true);
          }
          throw err;
        }),id?'成员信息已更新':'成员已创建',id?undefined:created=>{
          openDialog('成员已创建',detailGrid([['姓名',created.name],['手机号',created.phone]])+'<p class="form-hint">初始密码仅展示本次，请复制并通过可靠方式交给本人。关闭后不能再次查看，遗失可重置。</p><label>初始强密码<input id="temporary-password" readonly value="'+esc(created.temporaryPassword)+'" aria-label="初始强密码" autocomplete="off"></label><div class="form-actions">'+action('close-dialog','','已保存密码','btn primary')+'</div>','ACCOUNT CREATED');
        });
      }
      if(form.id==='password-form') {
        if(data.password!==data.confirmPassword) throw new Error('两次输入的密码不一致');
        if(new TextEncoder().encode(data.password).length>72) throw new Error('新密码不能超过 72 字节');
        return void mutate(()=>api('/admin/users/'+encodeURIComponent(id)+'/password',{method:'POST',body:{password:data.password}}),'密码已重置，原登录状态已失效');
      }
    } catch(error) {showFormError(error);}
  });
  $('login-form').addEventListener('submit',async event=>{
    event.preventDefault();
    const form=event.target,button=form.querySelector('button');
    if(button.disabled) return;
    button.disabled=true;button.textContent='正在登录…';$('login-error').hidden=true;
    try {
      const body=Object.fromEntries(new FormData(form));body.identifier=body.identifier.trim();
      const result=await api('/auth/login',{method:'POST',body});
      localStorage.setItem(tokenKey,result.token);
      if(result.logoutToken) localStorage.setItem(logoutKey,result.logoutToken);
      await enter(result.user);
    } catch(error) {logout(false);$('login-error').textContent=error.message;$('login-error').hidden=false;}
    finally {button.disabled=false;button.innerHTML='登录管理端 <span>→</span>';}
  });
  for(const dialog of document.querySelectorAll('dialog')) {
    dialog.addEventListener('cancel',event=>{if(state.busy) event.preventDefault();});
    dialog.addEventListener('click',event=>{if(event.target===dialog&&!state.busy){const rect=dialog.getBoundingClientRect();if(event.clientX<rect.left||event.clientX>rect.right||event.clientY<rect.top||event.clientY>rect.bottom) dialog.close();}});
    dialog.addEventListener('close',()=>{
      if(dialog.id==='detail-dialog'&&!dialog.open) {$('dialog-content').innerHTML='';dialogContext=null;}
      if(dialog.id==='confirm-dialog') confirmCallback=null;
      if(!document.querySelector('dialog[open]')) document.body.style.overflow='';
    });
    new MutationObserver(()=>{if(dialog.open) document.body.style.overflow='hidden';}).observe(dialog,{attributes:true,attributeFilter:['open']});
  }
  async function init() {
    if(!localStorage.getItem(tokenKey)) return logout(false);
    try {await enter(await api('/auth/me'));}
    catch(error) {logout(false);$('login-error').textContent=error.message;$('login-error').hidden=false;}
  }
  const crm=window.createPandoraCrm({state,esc,api,action,cell,table,paginated,toolbar,selectFilter,searchMatch,
    detailGrid,formActions,openDialog,confirmAction,mutate,tag,toast});
  init();
})();
