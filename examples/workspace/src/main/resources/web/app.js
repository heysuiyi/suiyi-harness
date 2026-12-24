'use strict';
const $ = id => document.getElementById(id);
const ui = {
  sections: [], current: null, sending: false, openFiles: new Set(['design-0.3.0.md']), preview: 0
};
function node(tag, cls = '', text = '') {
  const el = document.createElement(tag);
  el.className = cls;
  el.textContent = text;
  return el;
}
function icon(name) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  const use = document.createElementNS(svg.namespaceURI, 'use');
  use.setAttribute('href', '#' + name);
  svg.setAttribute('aria-hidden', 'true');
  svg.append(use);
  return svg;
}
function button(cls, symbol, title, action) {
  const btn = node('button', cls);
  btn.type = 'button';
  if (symbol) btn.append(icon(symbol));
  btn.append(node('span', '', title));
  btn.onclick = action;
  return btn;
}
async function api(path, options) {
  const response = await fetch('/api/' + path, options);
  if (!response.ok) throw Error(response.status === 404 ? '章节已不可用，请刷新目录。' : '请求失败，请检查本地服务。');
  return response.json();
}
function setDrawer(open) {
  document.body.classList.toggle('drawer', open);
  $('drawer').setAttribute('aria-expanded', String(open));
}
function searchOnly(text) {
  return /^(查找|搜索|找一下)/.test(text) || (text && !/摘录|这里|这节|本节|选中|这段|当前章节/.test(text));
}
function syncContext() {
  $('context').hidden = !ui.current || searchOnly($('question').value.trim());
}
function sectionLabel(item) {
  const repeated = ui.sections.some(other => other.file === item.file &&
    other.title === item.title && other.line !== item.line);
  return repeated ? 'L' + item.line + ' · ' + item.title : item.title;
}
function select(item) {
  ui.current = item;
  syncContext();
  $('focused').replaceChildren();
  if (item) {
    ui.openFiles.add(item.file);
    $('focused').append(icon('doc'), node('span', '', sectionLabel(item)));
    $('focused').title = item.file + ' · L' + item.line;
  }
  const suggestions = [];
  if (item) suggestions.push(['book', '摘录「' + sectionLabel(item) + '」', () => ask('摘录选中章节', item)]);
  else suggestions.push(['folder', '从工作区选取章节', showList]);
  suggestions.push(['search', '查找 核心抽象', () => ask('查找 核心抽象', null)]);
  suggestions.push(['search', '查找 工作区', () => ask('查找 工作区', null)]);
  $('prompts').replaceChildren(...suggestions.map(([symbol, label, action]) => {
    const row = button('prompt', symbol, label, action);
    row.append(icon('arrow'));
    return row;
  }));
  renderTree();
}
function renderTree() {
  const filter = $('filter').value.trim().toLowerCase();
  const tree = $('tree');
  tree.replaceChildren();
  for (const file of new Set(ui.sections.map(s => s.file))) {
    const items = ui.sections.filter(s => s.file === file && (s.file + ' ' + s.title).toLowerCase().includes(filter));
    if (!items.length) continue;
    const expanded = !!filter || ui.openFiles.has(file);
    const group = button('file', 'chevron', file, () => {
      if (expanded) ui.openFiles.delete(file); else ui.openFiles.add(file);
      if (filter) $('filter').value = '';
      renderTree();
    });
    group.setAttribute('aria-expanded', String(expanded));
    group.insertBefore(icon('doc'), group.lastChild);
    group.append(node('small', '', String(items.length)));
    tree.append(group);
    if (!expanded) continue;
    const list = node('div', 'branches');
    for (const item of items) {
      const row = button('section', null, sectionLabel(item), () => preview(item));
      if (ui.current?.key === item.key) {
        row.setAttribute('aria-current', 'true');
        row.append(icon('check'));
      }
      list.append(row);
    }
    tree.append(list);
  }
  if (!tree.childElementCount) tree.append(node('p', 'muted', '没有匹配的章节'));
}
function showList() {
  ui.preview++;
  $('preview').hidden = true;
  $('browser').hidden = false;
  setDrawer(true);
  $('filter').focus();
}
function plain(text) {
  return text.replace(/\[([^\]]+)]\([^)]+\)/g, '$1').replace(/\*\*/g, '').replace(/`/g, '');
}
function renderBody(text) {
  const body = $('body');
  body.replaceChildren();
  let code;
  for (const line of text.split('\n')) {
    if (line.startsWith('```')) {
      if (code) code = null;
      else { code = node('pre'); body.append(code); }
    } else if (code) code.append(document.createTextNode(line + '\n'));
    else if (line.startsWith('### ')) body.append(node('h3', '', plain(line.slice(4))));
    else if (line.startsWith('|')) {
      if (/^\|[ :-]+\|/.test(line)) continue;
      const row = node('div', 'tableRow');
      for (const cell of line.split('|').slice(1, -1)) row.append(node('span', '', plain(cell.trim())));
      body.append(row);
    } else if (line.trim()) body.append(node('p', '', plain(line)));
  }
}
async function preview(item) {
  const id = ++ui.preview;
  setDrawer(true);
  $('browser').hidden = true;
  $('preview').hidden = false;
  $('preview').scrollTop = 0;
  $('location').textContent = item.file + '  ·  L' + item.line + '  ·  ' + item.edition;
  $('heading').textContent = item.title;
  $('body').textContent = '正在读取…';
  $('extract').disabled = true;
  try {
    const data = await api('sections/' + encodeURIComponent(item.key));
    if (id !== ui.preview) return;
    select(item);
    renderBody(data.text);
    $('extract').disabled = false;
  } catch(e) {
    if (id === ui.preview) $('body').textContent = e.message;
  }
}
function scrollFeed() { $('feed').scrollTop = $('feed').scrollHeight; }
function assistant() {
  const reply = node('section', 'reply');
  const author = node('div', 'author');
  author.append(icon('book'), node('b', '', 'suiyi'));
  reply.append(author);
  $('messages').append(reply);
  return reply;
}
function sending(value) {
  ui.sending = value;
  syncContext();
  $('send').disabled = value || !$('question').value.trim();
  $('resetChat').disabled = value;
}
async function ask(text, item) {
  if (ui.sending || !text.trim()) return;
  if (searchOnly(text)) item = null;
  setDrawer(false);
  $('intro').hidden = true;
  const msg = node('div', 'bubble', text);
  if (item) msg.prepend(button('attachment', 'doc', sectionLabel(item), () => preview(item)));
  $('messages').append(msg);
  const reply = assistant();
  const status = node('small', 'status', '正在查阅…');
  reply.firstChild.append(status);
  sending(true);
  scrollFeed();
  try {
    const response = await api('ask', {
      method: 'POST', headers: item ? {'X-Section': item.key} : {}, body: text
    });
    const steps = response.activity.map(e => e === 'OBSERVED' ? '已摘录' : '已查找');
    steps.push(response.turns + ' 轮');
    status.textContent = steps.join(' · ');
    if (!['COMPLETED','NEEDS_INPUT'].includes(response.status)) {
      reply.append(node('p', 'error', '读取未完成（' + response.status + '），请重新选择章节。'));
      return;
    }
    reply.append(node('p', 'answer', plain(response.message)));
    for (const choice of response.choices) {
      const option = button('option', 'doc', sectionLabel(choice) + ' · ' + choice.file, () => {
        if (ui.sending) return;
        $('filter').value = '';
        select(choice);
        if (!$('preview').hidden) preview(choice);
        ask('摘录选中章节', choice);
      });
      option.append(icon('arrow'));
      reply.append(option);
    }
    for (const source of response.sources) {
      const link = button('citation', 'link', '来源  ' + source.file + ' · L' + source.line + '  ' + source.title,
        () => preview(source));
      reply.append(link);
    }
  } catch (e) {
    status.textContent = '未完成';
    reply.append(node('p', 'error', e.message));
  } finally {
    sending(false);
    scrollFeed();
  }
}
$('ask').onsubmit = e => {
  e.preventDefault();
  const text = $('question').value.trim();
  if (!text || ui.sending) return;
  $('question').value = '';
  ask(text, ui.current);
};
$('question').oninput = () => sending(ui.sending);
$('question').onkeydown = e => {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
    e.preventDefault();
    $('ask').requestSubmit();
  }
};
$('filter').oninput = renderTree;
$('pick').onclick = $('list').onclick = $('drawer').onclick = showList;
$('closePanel').onclick = () => setDrawer(false);
$('remove').onclick = () => { select(null); showList(); setDrawer(false); $('question').focus(); };
$('focused').onclick = () => preview(ui.current);
$('extract').onclick = () => ask('摘录选中章节', ui.current);
$('resetChat').onclick = () => {
  $('messages').replaceChildren();
  $('intro').hidden = false;
  $('question').value = '';
  sending(false);
};
document.addEventListener('keydown', e => { if (e.key === 'Escape') setDrawer(false); });
api('sections').then(items => {
  ui.sections = items;
  $('count').textContent = new Set(items.map(s => s.file)).size + ' 个文件 · ' + items.length + ' 节';
  select(items[0]);
}).catch(e => { $('tree').textContent = e.message; });
