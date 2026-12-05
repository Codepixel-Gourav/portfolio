let csrf = '';
let overview = null;
const loginPanel = document.querySelector('#login-panel');
const studio = document.querySelector('#studio');
const loginStatus = document.querySelector('#login-status');
const actionStatus = document.querySelector('#publishing-status');

async function getCsrf() {
  const r = await fetch('/api/admin/csrf', {credentials:'same-origin',cache:'no-store'});
  if (!r.ok) throw new Error('Could not start a secure admin session.');
  const value = await r.json();
  csrf = value.token;
  return csrf;
}

async function api(path, method='GET', body) {
  const headers = {Accept:'application/json'};
  const options = {method,headers,credentials:'same-origin',cache:'no-store'};
  if (body !== undefined) { headers['Content-Type']='application/json'; options.body=JSON.stringify(body); }
  if (!['GET','HEAD','OPTIONS'].includes(method)) headers['X-XSRF-TOKEN']=csrf || await getCsrf();
  const r = await fetch(path,options);
  if (r.status === 204) return null;
  const data = await r.json().catch(()=>({}));
  if (!r.ok) throw new Error(data.message || ('Request failed (' + r.status + ').'));
  return data;
}

function showStatus(node,message,error=false) {
  if (!node) return;
  node.textContent=message;
  node.style.color=error?'#ff8497':'';
}

function renderPosts(posts) {
  const root=document.querySelector('#posts');
  root.replaceChildren();
  if (!posts?.length) { root.innerHTML='<p class="muted">No posts yet. Turn on daily post approvals to create a 7-day schedule.</p>'; return; }
  for (const post of posts) {
    const card=document.createElement('article'); card.className='post-card';
    const img=document.createElement('img'); img.alt='Preview of '+post.title; img.loading='lazy'; img.src='/api/admin/social-card/'+post.id+'.png';
    const body=document.createElement('div');
    const meta=document.createElement('p'); meta.className='post-meta';
    const time=new Date(post.scheduledAt);
    meta.textContent=time.toLocaleString([], {dateStyle:'medium',timeStyle:'short'})+' · India time';
    const badge=document.createElement('span'); badge.className='badge '+post.status; badge.textContent=post.status; meta.append(badge);
    const mediaType=post.mediaType || 'IMAGE';
    const mediaBadge=document.createElement('span'); mediaBadge.className='badge media-type'; mediaBadge.textContent=mediaType; meta.append(mediaBadge);
    const title=document.createElement('h3'); title.textContent=post.title;
    const caption=document.createElement('p'); caption.className='post-caption'; caption.textContent=post.caption;
    body.append(meta,title,caption);
    if (post.failureNote) { const note=document.createElement('p'); note.className='status'; note.textContent=post.failureNote; body.append(note); }
    const actions=document.createElement('div'); actions.className='actions';
    if (post.status==='DRAFT') actions.append(actionButton('Send to Telegram for approval','submit-approval',post.id));
    if (post.status==='PENDING_APPROVAL') { const waiting=document.createElement('span'); waiting.className='badge'; waiting.textContent='Waiting for your Telegram approval'; actions.append(waiting); }
    if (post.status==='FAILED') actions.append(actionButton('Retry after checking Instagram','retry',post.id));
    if (['DRAFT','PENDING_APPROVAL','APPROVED','FAILED'].includes(post.status)) actions.append(actionButton('Cancel','cancel',post.id,true));
    body.append(actions); card.append(img,body); root.append(card);
  }
}

function actionButton(label,action,id,danger=false) {
  const b=document.createElement('button'); b.type='button'; b.className=danger?'danger':'secondary'; b.textContent=label;
  b.addEventListener('click',async()=>{
    b.disabled=true;
    try { await api('/api/admin/social/posts/'+id+'/'+action,'POST',{}); await loadOverview(); }
    catch(e) { alert(e.message); b.disabled=false; }
  });
  return b;
}

async function loadOverview() {
  overview=await api('/api/admin/social/overview');
  const state=document.querySelector('#connection-state');
  if (state) state.textContent=overview.connected ? 'Connected · @'+(overview.instagramUsername || 'Instagram account') : 'Not connected';
  const connectionHelp=document.querySelector('#connection-help');
  if (connectionHelp) connectionHelp.textContent=overview.connected
    ? 'The access token is stored encrypted on the server.'
    : 'Connect the Instagram business account before enabling publishing.';
  const toggle=document.querySelector('#publishing-toggle');
  toggle.checked=overview.publishingEnabled;
  toggle.disabled=!overview.connected || !overview.telegramApprovalConfigured;
  document.querySelector('#auto-hunt').disabled=!overview.telegramApprovalConfigured;
  const approvalHelp=document.querySelector('#approval-help');
  if (approvalHelp) approvalHelp.textContent=overview.telegramApprovalConfigured
    ? 'Every post requires Telegram approval. Approved posts publish only while Instagram publishing is enabled.'
    : 'Telegram approval is not configured yet. Add the Telegram bot settings in Render before starting.';
  const queuedCount=document.querySelector('#queued-count');
  if (queuedCount) queuedCount.textContent=overview.queuedCount;
  const pendingCount=document.querySelector('#pending-count');
  if (pendingCount) pendingCount.textContent=overview.pendingApprovalCount;
  const draftCount=document.querySelector('#draft-count');
  if (draftCount) draftCount.textContent=overview.draftCount;
  const failedCount=document.querySelector('#failed-count');
  if (failedCount) failedCount.textContent=overview.failedCount;
  const webhook=document.querySelector('#webhook-state');
  if (webhook) webhook.textContent=overview.webhookConfigured ? 'Webhook secrets are set. Subscribe the app to messages and comments in Meta to enable replies.' : 'Not active: set META_WEBHOOK_VERIFY_TOKEN and META_APP_SECRET in Render, then subscribe the callback in Meta.';
  renderPosts(overview.posts);
}

document.querySelector('#login-form').addEventListener('submit',async event=>{
  event.preventDefault(); showStatus(loginStatus,'Signing in…');
  const form=Object.fromEntries(new FormData(event.currentTarget));
  try { await api('/api/admin/login','POST',form); await loadOverview(); loginPanel.hidden=true; studio.hidden=false; }
  catch(e) { showStatus(loginStatus,e.message,true); }
});

document.querySelector('#publishing-toggle').addEventListener('change',async event=>{
  const toggle=event.currentTarget; toggle.disabled=true; showStatus(actionStatus,'Saving publishing setting…');
  try {
    const result=await api('/api/admin/social/publishing','PUT',{enabled:toggle.checked});
    overview=result;
    showStatus(actionStatus,toggle.checked?'Instagram publishing enabled. Posts still require Telegram approval.':'Publishing paused. Existing queue will not publish.');
    await loadOverview();
  } catch(e) { toggle.checked=!toggle.checked; showStatus(actionStatus,e.message,true); }
  finally { toggle.disabled=!overview?.connected; }
});

document.querySelector('#draft-form').addEventListener('submit',async event=>{
  event.preventDefault(); const form=event.currentTarget; const status=document.querySelector('#draft-status');
  const fields=Object.fromEntries(new FormData(form));
  fields.mediaType=fields.mediaType === 'REEL' ? 'REEL' : 'IMAGE';
  fields.scheduledAt=new Date(fields.scheduledAt).toISOString();
  const button=form.querySelector('[type=submit]'); button.disabled=true; showStatus(status,'Saving draft…');
  try { await api('/api/admin/social/posts','POST',fields); form.reset(); showStatus(status,'Post submitted. It will be sent to Telegram for approval.'); await loadOverview(); }
  catch(e) { showStatus(status,e.message,true); }
  finally { button.disabled=false; }
});

document.querySelector('#refresh').addEventListener('click',()=>loadOverview().catch(e=>showStatus(actionStatus,e.message,true)));
document.querySelector('#auto-hunt').addEventListener('click',async event=>{
  const button=event.currentTarget;
  const status=document.querySelector('#auto-hunt-status');
  button.disabled=true;
  showStatus(status,'Finding a fresh topic and preparing your Reel…');
  try {
    const result=await api('/admin/social-studio/auto-generate','POST',{});
    const time=new Date(result.suggestedScheduleTime).toLocaleString([], {dateStyle:'medium',timeStyle:'short'});
    showStatus(status,'Created “'+result.title+'” for '+time+' India time. Telegram preview is sent now or after rendering completes.');
    await loadOverview().catch(e=>showStatus(actionStatus,e.message,true));
  } catch(e) {
    showStatus(status,e.message,true);
  } finally {
    button.disabled=!overview?.telegramApprovalConfigured;
  }
});
document.querySelector('#logout').addEventListener('click',async()=>{
  try { await api('/api/admin/logout','POST',{}); window.location.reload(); }
  catch(e) { showStatus(actionStatus,e.message,true); }
});

(async()=>{
  try {
    await getCsrf();
    await api('/api/admin/session');
    loginPanel.hidden=true; studio.hidden=false;
    await loadOverview();
  } catch(e) {
    loginPanel.hidden=false; studio.hidden=true;
  }
})();

