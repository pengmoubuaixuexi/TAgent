const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {chromium} = require('playwright');

const origin = 'http://projects.test', root = path.resolve(__dirname, '../../main/resources/static');
const projectRoute = '/api/v1/projects/p1', created = [], attachments = [], deleted = [], messages = [];
let holdNext = false, release, lateRequest;
const detail = () => ({id: 'p1', name: '实验组', sources: [{id: 's1', version: 2, name: 'data.csv'}],
  sessions: created.map(sessionId => ({sessionId}))});

(async () => {
  const browser = await chromium.launch({headless: true, executablePath: process.env.CHROME_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'});
  const page = await browser.newPage(), errors = [];
  page.on('pageerror', e => errors.push(e.message));
  await page.route('**/*', async route => {
    const req = route.request(), url = new URL(req.url()), p = url.pathname;
    if (url.origin !== origin) return route.abort();
    if (!p.startsWith('/api/')) {
      const file = path.resolve(root, '.' + p);
      if (!file.startsWith(root + path.sep) || !fs.existsSync(file)) return route.fulfill({status:404});
      return route.fulfill({path:file});
    }
    const send = data => route.fulfill({json:{code:'0000',data}});
    if (p === '/api/v1/auth/me') return send({userId:'alice',username:'Alice',role:'USER'});
    if (p === '/api/v1/auth/csrf') return route.fulfill({json:{headerName:'X-CSRF-TOKEN',token:'test'}});
    if (p.endsWith('/query_available_agents')) return send([{agentId:'a1',agentName:'报告助手',strategy:'fixed',status:1}]);
    if (p === projectRoute) return send(detail());
    if (p === projectRoute + '/sessions' && req.method() === 'POST') {
      const sessionId = 'proj-session-' + (created.length + 1);
      created.push(sessionId);
      return send({sessionId});
    }
    if (p.startsWith('/api/v1/projects/for-session/')) return send(created.includes(p.split('/').at(-1)) ? {id:'p1',name:'实验组'} : null);
    if (p === projectRoute + '/sources/s1/versions') return send([2,1].map(version => ({id:'s1',name:'data.csv',version})));
    if (p.match(/\/sources\/s1\/versions\/[12]$/)) return send({sourceId:'s1',name:'data.csv',version:Number(p.split('/').at(-1)),text:'accuracy'});
    if (p === projectRoute + '/sources/s1/attachments') {
      const version = Number(url.searchParams.get('version')), attachmentId = 'f_copy' + (attachments.length + 1);
      attachments.push({version,attachmentId});
      if (holdNext) {
        holdNext = false;
        lateRequest();
        await new Promise(resolve => release = resolve);
      }
      return send({attachmentId, fileKind:'CSV', parseStatus:'READY', size:15});
    }
    if (req.method() === 'DELETE' && p.startsWith('/api/v1/agent/files/')) {
      deleted.push(p.split('/').at(-1));
      return send({});
    }
    if (p.endsWith('/conversations')) return send([{conversationId:'default:alice:personal-session',firstMessage:'我的个人对话'}]);
    if (p.endsWith('/conversation_messages')) return send({messages:[],hasMore:false});
    if (p.endsWith('/auto_agent')) {
      const body = req.postDataJSON();
      messages.push(body);
      const frame = 'event: message\ndata: ' + JSON.stringify({runId:body.runId,sessionId:body.sessionId,type:'summary',content:'完成'}) + '\n\n';
      return route.fulfill({contentType:'text/event-stream',body:frame});
    }
    return send([]);
  });
  try {
    await page.goto(origin + '/index.html?projectId=p1');
    await page.waitForFunction(() => state.sessionId === 'proj-session-1');
    assert.equal(await page.locator('#chatProjectLink').textContent(), '实验组');
    assert.deepEqual(created, ['proj-session-1']);
    await page.reload();
    await page.locator('#projectSourcePicker').waitFor();
    assert.equal(await page.evaluate(() => state.sessionId), 'proj-session-1');
    assert.equal(created.length, 1);
    await page.selectOption('#projectSourcePicker', 's1');
    await page.waitForFunction(() => ChatAttachments.payload().some(v => v.attachmentId === 'f_copy1'));
    await page.fill('#msgInput','根据数据写报告');
    const sent = page.waitForRequest(req => req.url().endsWith('/auto_agent'));
    await page.click('#sendBtn');
    await sent;
    await page.waitForFunction(() => !state.sending);
    assert.equal(messages[0].sessionId, 'proj-session-1');
    assert.deepEqual(messages[0].attachments, [{attachmentId:'f_copy1'}]);
    assert.deepEqual(attachments[0], {version:2,attachmentId:'f_copy1'});

    holdNext = true;
    const reached = new Promise(resolve => lateRequest = resolve);
    await page.selectOption('#projectSourcePicker','s1');
    await reached;
    await page.getByRole('button',{name:'历史',exact:true}).click();
    await page.locator('#historyList').getByText('我的个人对话').click();
    await page.waitForFunction(() => state.sessionId === 'personal-session' && document.querySelector('#chatProject').hidden);
    const removed = page.waitForResponse(res => res.request().method() === 'DELETE' && res.url().endsWith('/files/f_copy2'));
    release();
    await removed;
    assert.deepEqual(await page.evaluate(() => ChatAttachments.payload()), []);
    assert.deepEqual(deleted, ['f_copy2']);
    await page.goto(origin + '/index.html?projectId=p1&sessionId=proj-session-1&sourceId=s1&sourceVersion=1');
    await page.waitForFunction(() => ChatAttachments.payload().some(v => v.attachmentId === 'f_copy3'));
    assert.equal(attachments[2].version, 1, 'a link to an old version must not substitute the current one');
    assert.equal(await page.evaluate(() => state.sessionId), 'proj-session-1');
    assert.equal(created.length, 1);
    assert.deepEqual(errors, []);
    console.log('Project chat creation, restore, attachment submission, old versions and late-copy isolation passed.');
  } finally { await browser.close(); }
})().catch(e => { console.error(e); process.exitCode = 1; });
