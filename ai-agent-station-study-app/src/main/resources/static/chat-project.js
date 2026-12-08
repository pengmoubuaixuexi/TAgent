// A project's sources enter an ordinary run as explicitly selected, versioned chat attachments.
(() => {
  'use strict';
  const base = '/api/v1/projects';
  const encode = encodeURIComponent;
  let project = null, generation = 0, opening = false;

  async function read(url, options) {
    const response = await fetch(url, {cache: 'no-store', ...options});
    const body = await response.json().catch(() => ({}));
    if (!response.ok || body.code !== '0000') throw new Error(body.info || '项目空间暂时无法读取');
    return body.data;
  }

  function display(value) {
    project = value;
    const panel = document.getElementById('chatProject');
    panel.hidden = !value;
    const picker = document.getElementById('projectSourcePicker');
    picker.replaceChildren(new Option('引用项目资料…', ''));
    if (!value) return;
    const link = document.getElementById('chatProjectLink');
    link.textContent = value.name;
    link.href = '/projects.html?projectId=' + encode(value.id);
    for (const source of value.sources || []) picker.add(new Option(source.name + ' · V' + source.version, source.id));
    picker.hidden = picker.options.length === 1;
  }

  function switchSession(knownProject = null) {
    generation++;
    opening = false;
    display(knownProject);
  }

  async function restore(sessionId) {
    const turn = generation;
    try {
      const membership = await read(base + '/for-session/' + encode(sessionId));
      if (!membership || turn !== generation) return;
      const detail = await read(base + '/' + encode(membership.id));
      if (turn === generation) display(detail);
    } catch (_) { /* The ordinary chat remains available if project lookup is unavailable. */ }
  }

  function forgetEntry(url) {
    for (const key of ['projectId', 'sessionId', 'sourceId', 'sourceVersion']) url.searchParams.delete(key);
    history.replaceState(null, '', url.pathname + url.search + url.hash);
  }

  async function enter(url) {
    const id = url.searchParams.get('projectId');
    if (!id) return false;
    const turn = ++generation;
    opening = true;
    const owner = state.userId;
    try {
      const detail = await read(base + '/' + encode(id));
      if (generation !== turn || owner !== state.userId) return true;
      const sourceId = url.searchParams.get('sourceId');
      const requestedVersion = url.searchParams.get('sourceVersion');
      let source = sourceId ? detail.sources.find(row => row.id === sourceId) : null;
      if (sourceId && !source) throw new Error('这份资料已不在项目里');
      if (requestedVersion !== null) {
        const version = Number(requestedVersion);
        if (!source || !/^\d+$/.test(requestedVersion) || !Number.isSafeInteger(version) || version < 1 || version > source.version) {
          throw new Error('请选择有效的项目资料版本');
        }
        source = {...source, version};
      }
      const session = url.searchParams.get('sessionId');
      if (session) {
        if (!detail.sessions.some(row => row.sessionId === session)) throw new Error('这个会话不属于所选项目');
        const loaded = await loadConversation(conversationIdForSession(session), {project: detail});
        if (!loaded || state.sessionId !== session || project?.id !== id || owner !== state.userId) return true;
      } else {
        const row = await read(base + '/' + encode(id) + '/sessions', {method: 'POST',
          headers: {'Content-Type': 'application/json'}, body: '{}'});
        if (generation !== turn || owner !== state.userId) return true;
        newSession({sessionId: row.sessionId, project: detail});
      }
      forgetEntry(url);
      if (source) await window.ChatAttachments.addProjectSource(id, source);
    } catch (error) {
      if (turn !== generation || owner !== state.userId) return true;
      forgetEntry(url);
      newSession();
      alert('无法打开项目对话：' + error.message);
    } finally {
      if (generation === turn) opening = false;
    }
    return true;
  }

  function selectSource(picker) {
    const source = project?.sources?.find(row => row.id === picker.value);
    picker.value = '';
    if (source) window.ChatAttachments.addProjectSource(project.id, source).catch(error => alert(error.message));
  }
  function newChat() {
    if (project) location.assign('/index.html?projectId=' + encode(project.id));
    else newSession();
  }
  window.ChatProject = {enter, restore, switchSession, selectSource, newChat, busy: () => opening};
})();
