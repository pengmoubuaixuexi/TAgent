const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {chromium} = require('playwright');

const staticDir = path.resolve(__dirname, '../../main/resources/static');
const base = 'http://projects.test';
const prefix = '/api/v1/projects/p1';
const projectName = '实验 <img src=x>';
let exists = false, version = 0, revision = 1, linked = false, bound = false, approved = false, deletions = 0;
const fixtureRows = Array.from({length: 84}, (_, index) => `| 实验 ${index} | ${'sample123'.repeat(10)} |`);
let artifactText = ['实验准确率为 90%。', ...fixtureRows].join('\n');
const longPreview = ['实验准确率为 94%。', ...fixtureRows.slice(0, 50)].join('\n');
let previewCalls = 0, finishFirstPreview;
const firstPreviewPending = new Promise(resolve => { finishFirstPreview = resolve; });
const knownSource = () => ({id: 'source1', name: 'results.csv', version});
const summary = () => ({artifactId: 'doc1', title: '实验汇报', revision});
const citation = () => ({id: 'cite1', paragraphIndex: 1, sourceId: 'source1', sourceVersion: approved ? 2 : 1,
  currentVersion: version, quote: approved ? '精度,94%' : '精度,90%', currentQuote: version === 3 ? null : version === 1 ? '精度,90%' : '精度,94%',
  status: version === 3 ? 'MISSING' : approved || version === 1 ? 'CURRENT' : 'CHANGED'});

(async () => {
  const browser = await chromium.launch({headless: true, executablePath: process.env.CHROME_PATH || 'C:/Program Files/Google/Chrome/Application/chrome.exe'});
  const page = await browser.newPage();
  const errors = [];
  page.on('pageerror', e => errors.push(e.message));
  await page.route(base + '/**', async route => {
    const req = route.request(), url = new URL(req.url()), p = url.pathname;
    const post = req.method() === 'POST';
    const ok = data => route.fulfill({json: {code: '0000', data}});
    if (!p.startsWith('/api/')) {
      if (!/^\/(projects\.(html|js|css)|auth\.js|workspace-nav\.(js|css)|workspace-inbox\.(js|css))$/.test(p)) return route.fulfill({status: 404});
      return route.fulfill({path: path.join(staticDir, p.slice(1))});
    }
    if (p === '/api/v1/auth/me') return ok({userId: 'alice', role: 'USER'});
    if (p === '/api/v1/auth/csrf') return route.fulfill({json: {headerName: 'X-CSRF-TOKEN', token: 'local-test'}});
    if (post || req.method() === 'DELETE') assert.equal(req.headers()['x-csrf-token'], 'local-test');
    if (p === '/api/v1/agent/conversations') return ok([{conversationId: 'default:alice:abc', firstMessage: '实验初稿'}]);
    if (p === '/api/v1/agent/notifications') return ok([]);
    if (p === '/api/v1/projects') {
      if (post) { assert.equal(req.postDataJSON().name, projectName); exists = true; return ok({id:'p1', name: projectName}); }
      return ok(exists ? [{id: 'p1', name: projectName}] : []);
    }
    if (p === prefix && req.method() === 'DELETE') { deletions++; exists = false; return ok({}); }
    if (p === prefix) return ok({id: 'p1', name: projectName, sessions: linked ? [{sessionId: 'abc'}] : [], sources: version ? [knownSource()] : []});
    if (p === prefix + '/sessions' && post) { assert.equal(req.postDataJSON().sessionId, 'abc'); linked = true; return ok({sessionId:'abc'}); }
    if (p === prefix + '/artifacts') return ok(linked ? [summary()] : []);
    if (p === prefix + '/impacts') return ok(bound && citation().status !== 'CURRENT' ? [{...summary(), ...citation()}] : []);
    if (p === prefix + '/sources' && post) { version = 1; return ok(knownSource()); }
    if (p === prefix + '/sources/source1/versions') {
      if (post) {
        assert.ok(req.postData().includes('name="expectedVersion"\r\n\r\n' + version + '\r\n'));
        version++;
        return ok(knownSource());
      }
      return ok(Array.from({length: version}, (_, i) => ({...knownSource(), version: version - i})));
    }
    if (p.startsWith(prefix + '/sources/source1/versions/')) {
      const selected = Number(p.split('/').at(-1));
      return ok({sourceId:'source1',version:selected,name:'results.csv',text:['','精度,90%','精度,94%','实验指标,95%'][selected]});
    }
    if (p === prefix + '/artifacts/doc1') return ok({...summary(), paragraphs: [{index: 0, text: '# 组会汇报'}, {index: 1, text: artifactText}],
      citations: bound ? [citation()] : []});
    if (p === prefix + '/artifacts/doc1/citations' && post) {
      assert.deepEqual(req.postDataJSON(), {baseRevision: 1, paragraphIndex: 1, sourceId: 'source1', sourceVersion: 1, quote: '精度,90%'});
      bound = true;
      return ok({});
    }
    if (p === prefix + '/artifacts/doc1/preview' && post) {
      const body = req.postDataJSON();
      assert.equal(body.citationId, 'cite1');
      assert.equal(body.expectedSourceVersion, version);
      const newQuote = version === 3 ? '实验指标,95%' : '精度,94%';
      assert.equal(body.newQuote, newQuote);
      previewCalls++;
      if (previewCalls === 1) await firstPreviewPending;
      if (previewCalls === 2) return route.fulfill({status: 502, json: {info: '未能生成完整段落，请重试。'}});
      return ok({baseRevision: revision, paragraphIndex: 1, before: artifactText, replacement: version === 3 ? '实验准确率为 95%。' : longPreview,
        citationId: 'cite1', expectedSourceVersion: version, newQuote});
    }
    if (p === prefix + '/artifacts/doc1/apply' && post) {
      const body = req.postDataJSON();
      assert.equal(body.baseRevision, 1);
      assert.equal(body.before, artifactText);
      assert.equal(body.replacement, '新版实验准确率为 94%。');
      artifactText = body.replacement; approved = true; revision = 2;
      return ok({});
    }
    throw new Error('Unexpected request ' + req.method() + ' ' + p);
  });
  const ready = () => page.waitForFunction(() => !document.querySelector('.project-layout').inert);
  async function upload(button, content) {
    const chooser = page.waitForEvent('filechooser');
    await button.click();
    await (await chooser).setFiles({name: 'results.csv', mimeType:'text/csv', buffer: Buffer.from(content)});
    await ready();
  }
  try {
    await page.goto(base + '/projects.html');
    await page.locator('#project-name').fill(projectName);
    await page.getByRole('button', {name: '创建', exact: true}).click();
    await page.locator('#current-name').waitFor();
    assert.equal(await page.locator('#current-name').textContent(), projectName);
    assert.equal(await page.locator('#projects img').count(), 0);
    assert.equal(new URL(await page.getByText('新建项目对话').getAttribute('href'), base).searchParams.get('projectId'), 'p1');
    await upload(page.locator('#add-source'), '精度,90%');
    await page.locator('[data-view="sessions"]').click();
    await page.selectOption('#old-session', 'abc');
    await page.locator('#link-session button').click();
    await page.locator('#session-list a').waitFor();
    assert.equal(await page.locator('#session-list a').getAttribute('href'), '/index.html?projectId=p1&sessionId=abc');
    await page.locator('[data-view="documents"]').click();
    await page.locator('#artifact-list button').click();
    await page.locator('[data-paragraph="1"]').click();
    const versionsLoaded = page.waitForResponse(r => new URL(r.url()).pathname.endsWith('/sources/source1/versions') && r.request().method() === 'GET');
    await page.locator('#bind-citation summary').first().click();
    await versionsLoaded;
    await ready();
    await page.locator('#binding-quote').fill('精度,90%');
    await page.locator('#binding-form button').click();
    await page.getByText('引文仍可核实', {exact:true}).waitFor();
    await page.locator('[data-view="sources"]').click();
    await upload(page.getByRole('button', {name:'上传新版本'}), '精度,94%');
    await page.locator('#impact-list button').click();
    await page.waitForFunction(() => document.getElementById('revision-citation').value === 'cite1');
    assert.equal(await page.locator('#revision-citation').inputValue(), 'cite1');
    const previewButton = page.locator('#preview-revision');
    const previewRequest = page.waitForRequest(r => new URL(r.url()).pathname.endsWith('/artifacts/doc1/preview'));
    await previewButton.click();
    await previewRequest;
    assert.equal(await previewButton.isDisabled(), true);
    assert.equal(await previewButton.textContent(), '正在生成…');
    assert.match(await page.locator('#preview-status').textContent(), /较长的段落/);
    await page.locator('#edit-form').dispatchEvent('submit');
    finishFirstPreview();
    await page.locator('#replacement').waitFor();
    await page.waitForFunction(() => document.activeElement.id === 'replacement');
    assert.equal(await previewButton.isEnabled(), true);
    assert.equal(previewCalls, 1);
    assert.equal(approved, false);
    const replacement = page.locator('#replacement');
    const previewBoxes = () => page.evaluate(() => ['original-paragraph', 'replacement'].map(id => {
      const panel = document.getElementById(id);
      const bounds = panel.getBoundingClientRect();
      return {x: bounds.x, y: bounds.y, height: bounds.height, fits: panel.scrollHeight <= panel.clientHeight + 1};
    }));
    const [beforeDesktop, afterDesktop] = await previewBoxes();
    assert.equal(beforeDesktop.y, afterDesktop.y);
    assert.ok(beforeDesktop.fits && afterDesktop.fits && afterDesktop.height > 600);
    await page.setViewportSize({width: 375, height: 740});
    await page.waitForFunction(() => {
      const field = document.getElementById('replacement');
      return field.scrollHeight <= field.clientHeight + 1;
    });
    const [beforeMobile, afterMobile] = await previewBoxes();
    assert.equal(beforeMobile.x, afterMobile.x);
    assert.ok(beforeMobile.fits && afterMobile.fits && afterMobile.y >= beforeMobile.y + beforeMobile.height);
    await replacement.fill('新版实验准确率为 94%。');
    assert.ok((await previewBoxes())[1].height < afterMobile.height);
    await page.setViewportSize({width: 1280, height: 720});
    await page.locator('#apply-form button[type="submit"]').click();
    await page.getByText('段落已保存为文档 v2。').waitFor();
    assert.equal(await page.locator('#impact-list button').count(), 0);
    assert.match(await page.locator('[data-paragraph="0"]').textContent(), /# 组会汇报/);
    assert.match(await page.locator('[data-paragraph="1"]').textContent(), /新版实验准确率为 94%。/);
    await page.locator('[data-view="sources"]').click();
    await page.getByRole('button', {name:'查看资料'}).click();
    await page.selectOption('#reader-version', '1');
    await ready();
    assert.equal(await page.locator('#chat-with-version').getAttribute('href'),'/index.html?projectId=p1&sourceId=source1&sourceVersion=1');
    await upload(page.getByRole('button', {name:'上传新版本'}), '实验指标,95%');
    await page.locator('#impact-list button').click();
    await page.locator('#look-up-quote').click();
    await page.locator('#latest-source-text').waitFor();
    assert.equal(await page.locator('#latest-source-text').textContent(), '实验指标,95%');
    assert.equal(await page.locator('#new-quote').evaluate(e=>e.required), true);
    await page.locator('#new-quote').fill('实验指标,95%');
    await previewButton.click();
    await page.locator('#preview-status.error').waitFor();
    assert.equal(await page.locator('#preview-status').textContent(), '未能生成完整段落，请重试。');
    assert.equal(await previewButton.isEnabled(), true);
    await previewButton.click();
    await page.locator('#replacement').waitFor();
    await page.locator('#discard').click();
    assert.equal(revision, 2);
    await page.setViewportSize({width: 375, height: 740});
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    await page.locator('.project-settings summary').click();
    page.once('dialog', d => d.dismiss());
    await page.locator('#delete-project').click();
    assert.equal(deletions, 0);
    page.once('dialog', d => { assert.match(d.message(), /全部资料版本.*普通聊天与已有产物会保留/); return d.accept(); });
    await page.locator('#delete-project').click();
    await page.locator('#empty-project').waitFor();
    assert.equal(deletions, 1);
    assert.equal(await page.locator('#project-detail').isVisible(), false);
    assert.equal(new URL(page.url()).search, '');
    assert.deepEqual(errors, []);
    console.log('Project space source replacement and reviewed paragraph revision passed.');
  } finally { finishFirstPreview(); await browser.close(); }
})().catch(e => {console.error(e); process.exitCode = 1;});
