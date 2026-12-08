(() => {
  'use strict';
  const $ = id => document.getElementById(id);
  const api = '/api/v1/projects', enc = encodeURIComponent;
  let project, artifact, paragraph, preview, reader, uploadTarget, busy = false;
  let projects = [], impacts = [], documents = [], conversations = null;
  const projectPath = () => api + '/' + enc(project.id);
  const artifactPath = () => projectPath() + '/artifacts/' + enc(artifact.artifactId);
  const chatUrl = (params = {}) => '/index.html?' + new URLSearchParams({projectId: project.id, ...params});

  function el(tag, text, cls) {
    const node = document.createElement(tag);
    if (text != null) node.textContent = text;
    if (cls) node.className = cls;
    return node;
  }
  function button(label, click) {
    const node = el('button', label);
    node.type = 'button';
    node.onclick = click;
    return node;
  }
  function link(label, url) {
    const node = el('a', label, 'button');
    node.href = url;
    return node;
  }
  function option(value, text) {
    const node = el('option', text);
    node.value = value;
    return node;
  }
  function empty(node, text) {
    node.replaceChildren(el('p', text, 'hint'));
  }
  function notice(text = '', error = false) {
    $('notice').textContent = text;
    $('notice').classList.toggle('error', error);
  }
  async function request(url, body, method = body === undefined ? 'GET' : 'POST') {
    const options = {method, headers: {Accept: 'application/json'}, cache: 'no-store'};
    if (body !== undefined) {
      if (body instanceof FormData) options.body = body;
      else {
        options.headers['Content-Type'] = 'application/json';
        options.body = JSON.stringify(body);
      }
    }
    const res = await fetch(url, options);
    const payload = await res.json().catch(() => null);
    if (!res.ok || payload?.code !== '0000') {
      const error = new Error(payload?.info || '请求失败（HTTP ' + res.status + '）');
      error.status = res.status;
      throw error;
    }
    return payload.data;
  }
  async function action(label, work, inlineError) {
    if (busy) return false;
    busy = true;
    const layout = document.querySelector('.project-layout');
    layout.inert = true;
    $('reload-conflict').hidden = true;
    notice(label);
    try {
      notice((await work()) || '');
      return true;
    }
    catch (error) {
      notice(error.message, true);
      if (inlineError) {
        inlineError.textContent = error.message;
        inlineError.classList.add('error');
      }
      $('reload-conflict').hidden = error.status !== 409 || !project;
      return false;
    }
    finally { layout.inert = false; busy = false; }
  }
  function clearPreview() {
    preview = null;
    $('apply-form').hidden = true;
    $('replacement').value = '';
    $('preview-status').textContent = '';
    $('preview-status').classList.remove('error');
    $('original-paragraph').textContent = '';
  }
  const fitPreviewWithScript = !CSS.supports('field-sizing', 'content');
  function fitReplacement() {
    if (!fitPreviewWithScript || $('apply-form').hidden) return;
    const replacement = $('replacement');
    replacement.style.height = 'auto';
    const borderHeight = replacement.offsetHeight - replacement.clientHeight;
    replacement.style.height = (replacement.scrollHeight + borderHeight) + 'px';
  }
  if (fitPreviewWithScript) {
    $('replacement').addEventListener('input', fitReplacement);
    window.addEventListener('resize', fitReplacement);
  }
  function canLeave() {
    return !preview || window.confirm('离开后将丢弃尚未保存的修订预览，继续吗？');
  }
  function chooseView(name) {
    for (const tab of document.querySelectorAll('[data-view]')) {
      const chosen = tab.dataset.view === name;
      tab.setAttribute('aria-pressed', String(chosen));
      tab.classList.toggle('active', chosen);
      $(tab.dataset.view + '-view').hidden = !chosen;
    }
  }
  function renderProjects() {
    const list = $('project-list');
    list.replaceChildren();
    for (const entry of projects) {
      const item = button(entry.name, () => {
        if (entry.id !== project?.id && canLeave()) action('正在打开项目…', () => openProject(entry.id));
      });
      item.setAttribute('aria-current', String(entry.id === project?.id));
      list.append(item);
    }
    if (!projects.length) empty(list, '还没有项目。');
  }
  async function openProject(id) {
    const path = api + '/' + enc(id);
    const [detail, docs, changes] = await Promise.all([request(path), request(path + '/artifacts'), request(path + '/impacts')]);
    project = detail;
    documents = docs;
    impacts = changes;
    reader = artifact = paragraph = null;
    clearPreview();
    $('project-detail').hidden = false;
    $('empty-project').hidden = true;
    $('source-reader').hidden = $('artifact-reader').hidden = true;
    $('current-name').textContent = project.name;
    $('new-chat').href = chatUrl();
    history.replaceState(null, '', '/projects.html?' + new URLSearchParams({projectId: id}));
    chooseView('sources');
    renderProjects();
    renderSources();
    renderArtifacts();
    renderSessions();
    renderImpacts();
  }
  function pickUpload(source) {
    uploadTarget = source;
    $('source-upload').value = '';
    $('source-upload').click();
  }
  function renderSources() {
    const list = $('source-list');
    list.replaceChildren();
    for (const source of project.sources) {
      const item = el('div', null, 'item'), row = el('div', null, 'row');
      row.append(el('span', source.name, 'name'), el('span', 'v' + source.version, 'version'));
      const actions = el('div', null, 'actions');
      actions.append(button('查看资料', () => action('正在读取资料…', () => openSource(source))),
        button('上传新版本', () => pickUpload(source)), link('带入新对话', chatUrl({sourceId: source.id})));
      item.append(row, actions);
      list.append(item);
    }
    if (!project.sources.length) empty(list, '这个项目还没有资料。');
  }
  async function openSource(source) {
    const path = projectPath() + '/sources/' + enc(source.id) + '/versions';
    const [versions, detail] = await Promise.all([request(path), request(path + '/' + source.version)]);
    reader = source;
    $('reader-name').textContent = detail.name;
    $('reader-version').replaceChildren(...versions.map(v => option(v.version, 'v' + v.version)));
    $('reader-version').value = String(source.version);
    $('reader-text').textContent = detail.text || '此版本未提取到可引用的文本，可以把原文件带入对话。';
    $('chat-with-version').href = chatUrl({sourceId: source.id, sourceVersion: detail.version});
    $('source-reader').hidden = false;
  }
  function renderImpacts() {
    const list = $('impact-list');
    $('impact-panel').hidden = !impacts.length;
    list.replaceChildren();
    for (const change of impacts) {
      const item = button(change.title + ' · 第 ' + (change.paragraphIndex + 1) + ' 段', () => {
        if (canLeave()) action('正在定位引用…', () => openArtifact(change.artifactId, change.paragraphIndex, change.id));
      });
      item.append(el('small', evidenceStatus(change), 'paragraph-text needs-review'));
      list.append(item);
    }
  }
  function renderArtifacts() {
    const list = $('artifact-list');
    list.replaceChildren();
    for (const doc of documents) {
      const item = button(doc.title + ' · v' + doc.revision, () => {
        if (doc.artifactId !== artifact?.artifactId && canLeave()) action('正在读取文档…', () => openArtifact(doc.artifactId));
      });
      item.setAttribute('aria-current', String(doc.artifactId === artifact?.artifactId));
      const count = new Set(impacts.filter(i => i.artifactId === doc.artifactId).map(i => i.paragraphIndex)).size;
      if (count) item.append(el('small', count + ' 段待复核', 'paragraph-text needs-review'));
      list.append(item);
    }
    if (!documents.length) empty(list, '还没有 Markdown 文档。可在项目对话中让 Agent 保存文档，也可以关联已有文档的对话。');
  }
  async function openArtifact(id, index, citationId) {
    const detail = await request(projectPath() + '/artifacts/' + enc(id));
    artifact = detail;
    paragraph = null;
    clearPreview();
    chooseView('documents');
    renderArtifacts();
    $('artifact-name').textContent = detail.title;
    $('artifact-revision').textContent = 'v' + detail.revision;
    $('artifact-reader').hidden = false;
    $('paragraph-editor').hidden = true;
    const list = $('paragraph-list');
    list.replaceChildren();
    for (const entry of detail.paragraphs) {
      const item = button('第 ' + (entry.index + 1) + ' 段', () => {
        if (paragraph?.index !== entry.index && canLeave()) editParagraph(entry);
      });
      item.dataset.paragraph = entry.index;
      item.append(el('span', entry.text, 'paragraph-text'));
      list.append(item);
    }
    if (!detail.paragraphs.length) empty(list, '文档里还没有可修订的段落。');
    const selected = detail.paragraphs.find(p => p.index === index);
    if (selected) editParagraph(selected, citationId);
  }
  function sourceName(id) {
    return project.sources.find(s => s.id === id)?.name || '引用资料';
  }
  function setBindingVersion() {
    const source = project.sources.find(s => s.id === $('binding-source').value);
    $('binding-version').replaceChildren();
    if (source) $('binding-version').append(option(source.version, 'v' + source.version));
    $('binding-text-box').open = false;
    $('binding-text').textContent = $('binding-quote').value = '';
  }
  async function listBindingVersions() {
    const id = $('binding-source').value;
    const versions = await request(projectPath() + '/sources/' + enc(id) + '/versions');
    $('binding-version').replaceChildren(...versions.map(v => option(v.version, 'v' + v.version)));
  }
  function evidenceStatus(c) {
    return c.status === 'CHANGED' ? '引文有变化' : c.status === 'MISSING' ? '最新版未定位到原引文' : '引文仍可核实';
  }
  function paragraphCitations() {
    return artifact.citations.filter(c => c.paragraphIndex === paragraph.index);
  }
  function selectedCitation() {
    return paragraphCitations().find(c => String(c.id) === $('revision-citation').value);
  }
  function editParagraph(entry, citationId) {
    paragraph = entry;
    clearPreview();
    for (const item of $('paragraph-list').children) item.setAttribute('aria-current', String(item.dataset.paragraph === String(entry.index)));
    $('paragraph-title').textContent = '修订第 ' + (entry.index + 1) + ' 段';
    $('paragraph-editor').hidden = false;
    $('binding-source').replaceChildren(...project.sources.map(s => option(s.id, s.name + ' · v' + s.version)));
    setBindingVersion();
    $('bind-citation').open = false;
    $('bind-citation').hidden = !project.sources.length;
    $('revision-instruction').value = '';
    $('revision-citation').replaceChildren(option('', '按修改要求修订'));
    const list = $('citation-list');
    list.replaceChildren();
    for (const citation of paragraphCitations()) {
      const title = sourceName(citation.sourceId) + ' · v' + citation.sourceVersion + ' → v' + citation.currentVersion;
      const box = el('div', null, 'item');
      box.append(el('strong', title), el('p', evidenceStatus(citation), citation.status === 'CURRENT' ? 'hint' : 'needs-review'));
      const compare = el('div', null, 'compare');
      for (const [label, quote] of [['引用时的原文', citation.quote], ['最新版对应原文', citation.currentQuote]]) {
        const column = el('div');
        column.append(el('h5', label), el('pre', quote || '未定位到对应原文，请核对最新版资料。', 'text'));
        compare.append(column);
      }
      box.append(compare);
      list.append(box);
      $('revision-citation').append(option(citation.id, title + ' · ' + evidenceStatus(citation)));
    }
    if (!list.children.length) empty(list, '本段尚未关联可核实的资料引文。');
    if (citationId != null) $('revision-citation').value = String(citationId);
    configureCitation();
    $('paragraph-editor').scrollIntoView({block: 'nearest'});
  }
  function configureCitation() {
    const citation = selectedCitation();
    const needsQuote = !!citation && !citation.currentQuote;
    $('new-quote-field').hidden = !needsQuote;
    $('new-quote').required = needsQuote;
    $('new-quote').value = '';
    $('latest-source-text').hidden = true;
    $('latest-source-text').textContent = '';
    $('revision-instruction').value = citation ? '根据新版资料更新本段，保留与本次变化无关的内容。' : '';
    clearPreview();
  }
  function renderSessions() {
    const list = $('session-list'), selector = $('old-session');
    list.replaceChildren();
    const linked = new Set(project.sessions.map(s => s.sessionId));
    for (const session of project.sessions) {
      const known = conversations?.find(c => c.id === session.sessionId);
      list.append(link(known?.label || session.sessionId, chatUrl({sessionId: session.sessionId})));
    }
    if (!linked.size) empty(list, '还没有项目对话。');
    const available = (conversations || []).filter(c => !linked.has(c.id));
    selector.replaceChildren(option('', available.length ? '选择已有对话' : '暂无可关联的对话'),
      ...available.map(c => option(c.id, c.label)));
    selector.disabled = !available.length;
    $('link-session').querySelector('button').disabled = !available.length;
  }
  async function openSessions() {
    if (!conversations) {
      const user = await request('/api/v1/auth/me');
      const rows = await request('/api/v1/agent/conversations?userId=' + enc(user.userId));
      const prefix = 'default:' + user.userId + ':';
      conversations = rows.map(c => ({
        id: c.conversationId.startsWith(prefix) ? c.conversationId.slice(prefix.length) : c.conversationId,
        label: c.firstMessage?.slice(0, 80) || c.conversationId
      }));
    }
    renderSessions();
    chooseView('sessions');
  }
  for (const tab of document.querySelectorAll('[data-view]')) {
    tab.onclick = () => tab.dataset.view === 'sessions'
      ? action('正在读取对话…', openSessions) : chooseView(tab.dataset.view);
  }
  $('create-project').onsubmit = e => {
    e.preventDefault();
    const name = $('project-name').value.trim();
    if (!name || !canLeave()) return;
    action('正在创建项目…', async () => {
      const entry = await request(api, {name});
      projects = await request(api);
      await openProject(entry.id);
      $('project-name').value = '';
      return '项目已创建。';
    });
  };
  $('link-session').onsubmit = e => {
    e.preventDefault();
    const sessionId = $('old-session').value;
    if (!sessionId || !canLeave()) return;
    action('正在关联对话…', async () => {
      await request(projectPath() + '/sessions', {sessionId});
      await openProject(project.id);
      chooseView('sessions');
      return '对话已关联。';
    });
  };
  $('delete-project').onclick = () => {
    const name = project.name;
    if (!window.confirm('确定删除项目「' + name + '」？此操作会删除项目资料、全部资料版本及其引用关系。普通聊天与已有产物会保留。')) return;
    action('正在删除项目…', async () => {
      await request(projectPath(), undefined, 'DELETE');
      project = artifact = paragraph = reader = null;
      impacts = documents = [];
      clearPreview();
      $('project-detail').hidden = true;
      $('empty-project').hidden = false;
      history.replaceState(null, '', '/projects.html');
      projects = await request(api);
      renderProjects();
      if (projects.length) await openProject(projects[0].id);
      return '项目已删除。';
    });
  };
  $('add-source').onclick = () => pickUpload(null);
  $('source-upload').onchange = () => {
    const file = $('source-upload').files[0], old = uploadTarget;
    if (!file) return;
    if (!file.size || file.size > 8 * 1024 * 1024) {
      notice('请选择非空资料，大小不超过 8 MiB。', true);
      return;
    }
    if (!canLeave()) return;
    action('正在读取资料并检查引用…', async () => {
      const body = new FormData();
      body.append('file', file);
      if (old) body.append('expectedVersion', old.version);
      const path = projectPath() + '/sources' + (old ? '/' + enc(old.id) + '/versions' : '');
      await request(path, body);
      await openProject(project.id);
      if (!old) return '资料已添加。';
      const count = new Set(impacts.filter(i => i.sourceId === old.id).map(i => i.artifactId + '/' + i.paragraphIndex)).size;
      return count ? '新版已保存，' + count + ' 段需要复核。' : '新版已保存，已关联的引文中没有发现需要复核的段落。';
    });
  };
  $('reader-version').onchange = () => action('正在读取此版本…', async () => {
    const selected = $('reader-version').value;
    let item;
    try { item = await request(projectPath() + '/sources/' + enc(reader.id) + '/versions/' + enc(selected)); }
    catch (error) {
      $('reader-version').value = new URL($('chat-with-version').href).searchParams.get('sourceVersion');
      throw error;
    }
    $('reader-name').textContent = item.name;
    $('reader-text').textContent = item.text || '此版本未提取到可引用的文本，可以把原文件带入对话。';
    $('chat-with-version').href = chatUrl({sourceId: reader.id, sourceVersion: item.version});
  });
  $('binding-form').onsubmit = e => {
    e.preventDefault();
    const source = project.sources.find(s => s.id === $('binding-source').value);
    if (!source || !canLeave()) return;
    action('正在核对引文…', async () => {
      await request(artifactPath() + '/citations', {baseRevision: artifact.revision, paragraphIndex: paragraph.index,
        sourceId: source.id, sourceVersion: Number($('binding-version').value), quote: $('binding-quote').value});
      await openArtifact(artifact.artifactId, paragraph.index);
      impacts = await request(projectPath() + '/impacts');
      renderImpacts();
      renderArtifacts();
      return '引文已核对并关联。';
    });
  };
  $('bind-citation').ontoggle = () => {
    if ($('bind-citation').open) action('正在读取可引用版本…', listBindingVersions);
  };
  $('binding-source').onchange = () => {
    setBindingVersion();
    action('正在读取可引用版本…', listBindingVersions);
  };
  $('binding-version').onchange = () => {
    $('binding-text-box').open = false;
    $('binding-text').textContent = $('binding-quote').value = '';
  };
  $('binding-text-box').ontoggle = () => {
    if (!$('binding-text-box').open) return;
    action('正在读取引文来源…', async () => {
      const path = projectPath() + '/sources/' + enc($('binding-source').value) + '/versions/' + enc($('binding-version').value);
      $('binding-text').textContent = (await request(path)).text;
    });
  };
  $('look-up-quote').onclick = () => action('正在读取最新版资料…', async () => {
    const c = selectedCitation();
    const path = projectPath() + '/sources/' + enc(c.sourceId) + '/versions/' + enc(c.currentVersion);
    $('latest-source-text').textContent = (await request(path)).text;
    $('latest-source-text').hidden = false;
  });
  $('revision-citation').onchange = configureCitation;
  $('edit-form').onsubmit = async e => {
    e.preventDefault();
    if (busy) return;
    const citation = selectedCitation(), instruction = $('revision-instruction').value.trim();
    if (!instruction || !canLeave()) return;
    const submit = $('preview-revision'), status = $('preview-status');
    clearPreview();
    submit.disabled = true;
    submit.textContent = '正在生成…';
    $('edit-form').setAttribute('aria-busy', 'true');
    status.textContent = '较长的段落可能分次生成，请等待完整预览。';
    let ready;
    try {
      ready = await action('正在生成段落修订预览…', async () => {
        const data = {baseRevision: artifact.revision, paragraphIndex: paragraph.index, instruction};
        if (citation) {
          data.citationId = citation.id;
          data.expectedSourceVersion = citation.currentVersion;
          data.newQuote = citation.currentQuote || $('new-quote').value;
        }
        preview = await request(artifactPath() + '/preview', data);
        $('original-paragraph').textContent = preview.before;
        const replacement = $('replacement');
        replacement.value = preview.replacement;
        replacement.setSelectionRange(0, 0);
        $('apply-form').hidden = false;
        fitReplacement();
        status.textContent = '';
        return '请核对修改前后的段落，确认后保存。';
      }, status);
    } finally {
      submit.disabled = false;
      submit.textContent = '预览段落修订';
      $('edit-form').removeAttribute('aria-busy');
    }
    if (ready) {
      $('apply-form').scrollIntoView({block: 'start'});
      $('replacement').focus({preventScroll: true});
    }
  };
  $('discard').onclick = () => { clearPreview(); notice('预览已放弃。'); };
  $('reload-conflict').onclick = () => {
    if (!canLeave()) return;
    const doc = !$('documents-view').hidden ? artifact?.artifactId : null;
    action('正在读取最新版本…', async () => {
      await openProject(project.id);
      if (doc) await openArtifact(doc);
      return '已读取最新版本，请重新核对。';
    });
  };
  $('apply-form').onsubmit = e => {
    e.preventDefault();
    if (!preview || !$('replacement').value.trim()) return;
    action('正在保存新版本…', async () => {
      await request(artifactPath() + '/apply', {...preview, replacement: $('replacement').value});
      const id = artifact.artifactId, index = paragraph.index;
      clearPreview();
      [documents, impacts] = await Promise.all([request(projectPath() + '/artifacts'), request(projectPath() + '/impacts')]);
      renderImpacts();
      await openArtifact(id, index);
      return '段落已保存为文档 v' + artifact.revision + '。';
    });
  };
  action('正在加载项目…', async () => {
    projects = await request(api);
    renderProjects();
    const id = new URLSearchParams(location.search).get('projectId') || projects[0]?.id;
    if (id) await openProject(id);
  });
})();
