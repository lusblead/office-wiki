import type { EditorView } from 'codemirror';
import { ApiError, WikiApi } from './api';
import type { BackupList, Page, Preview, PreviewInput, Receipt, Session } from './api';
import { draftFromPage, readDraft, removeDraft, saveDraft } from './drafts';
import type { Draft, DraftUpload } from './drafts';
import { renderMarkdown } from './markdown';
import { renderDiff } from './diff';
import { bindInternalPageLinks, mountBacklinks, pageLinkMarkdown, showPageLinkPicker } from './page-links';
import { attachmentConfirmation, attachmentMarkdown, bindAttachmentDownloads, hasVersionedAttachmentLink, mountAttachments, mountUploadPanel, referencedUploads, uploadUnavailable } from './attachments';
import { mountExportPanel } from './export-panel';
import { mountImportPanel } from './import-panel';
import { readPendingImports } from './import-state';
import { applyPreferences, readPreferences, showReadingSettings } from './reading-preferences';
import { mountLibrary, mountPageContext, mountReadingContents, readLocalReading, readingHref, readingRoute, rememberRead, toggleFavorite } from './knowledge-navigation';
import './style.css';
import './reading.css';

const api = new WikiApi();
const root = document.querySelector<HTMLDivElement>('#app')!;
let session: Session | null = null;
let pages: Page[] = [];
let page: Page | null = null;
let currentHead: Page | null = null;
let draft: Draft | null = null;
let mode: 'read' | 'edit' | 'data' = 'read';
let editor: EditorView | null = null;
let pageLinkPicker: HTMLDialogElement | null = null;
let attachmentPanelDispose: (() => void) | null = null;
let portableDispose: (() => void) | null = null;
let hasMore = false;
let query = '';
let searchSnapshot: string | undefined;
let searchCursor: string | undefined;
let sidebarOpen = false;
let detailsOpen = false;
let busy = false;
let previewMode = false;
let conflict = false;
let storageFailed = false;
let pageRequest = 0;
let listRequest = 0;
let listIsSearch = false;
let toastTimer: ReturnType<typeof setTimeout> | undefined;

function el<K extends keyof HTMLElementTagNameMap>(tag: K, className = '', text?: string): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  node.className = className;
  if (text !== undefined) node.textContent = text;
  return node;
}
function button(label: string, action: () => void | Promise<void>, kind = 'button'): HTMLButtonElement {
  const node = el('button', kind, label);
  node.type = 'button';
  node.addEventListener('click', () => { void Promise.resolve(action()).catch(showError); });
  return node;
}
function date(value?: string) {
  if (!value) return '时间未提供';
  const stamp = new Date(value);
  return Number.isNaN(stamp.valueOf()) ? value : new Intl.DateTimeFormat('zh-CN', { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' }).format(stamp);
}
function toast(message: string, error = false) {
  const target = document.querySelector<HTMLElement>('#notice');
  if (!target) return;
  clearTimeout(toastTimer);
  target.textContent = message;
  target.className = `notice ${error ? 'error' : ''}`;
  target.hidden = false;
  toastTimer = setTimeout(() => { target.hidden = true; }, error ? 14000 : 6500);
}
function messageFor(error: unknown) {
  if (error instanceof ApiError) {
    if (error.status === 401) return '会话已失效。草稿仍保存在本机，请重新连接后继续。';
    if (error.status === 403) return '此操作被拒绝。请确认本地会话、当前主题和安全校验，不会绕过权限重试。';
    if (error.status === 409) return '页面已有新版本，未覆盖最新内容。草稿已保留，请重新比较。';
    if (error.status === 413) return '内容超过服务上限。请缩短正文后重新查看变更。';
    if (error.status >= 500) return `服务暂时无法完成请求（${error.status}）。请保留草稿后重试。`;
    return error.message;
  }
  return '无法连接本地服务。请检查服务是否仍在运行；本机草稿不会因此删除。';
}
function showError(error: unknown) { toast(messageFor(error), true); }
function namespace() { return session!.scope.namespaceId; }
function persistDraft(silent = true) {
  if (!draft || !session) return;
  try {
    draft.savedAt = new Date().toISOString();
    saveDraft(namespace(), draft);
    storageFailed = false;
    const status = document.querySelector('#draft-status');
    if (status) status.textContent = draft.pending ? '发布结果待核实 · 草稿已保留' : `草稿已暂存于本机 · ${date(draft.savedAt)}`;
    if (!silent) toast('草稿已暂存于当前浏览器，尚未发布。');
  } catch {
    storageFailed = true;
    toast('浏览器无法暂存草稿。请勿刷新或关闭，先复制正文到安全位置。', true);
  }
}
function destroyEditor() {
  portableDispose?.(); portableDispose = null;
  attachmentPanelDispose?.(); attachmentPanelDispose = null;
  if (pageLinkPicker?.isConnected) pageLinkPicker.close();
  pageLinkPicker = null;
  editor?.destroy(); editor = null;
}

function renderShell() {
  destroyEditor();
  root.innerHTML = `<div class="workbench"><div id="drawer-shade" class="drawer-shade" hidden></div><aside id="sidebar" class="sidebar" aria-label="页面导航"><div class="brand"><span class="brand-mark" aria-hidden="true">W</span><button id="reading-home" class="text-button" title="回到知识库首页"><strong>Office Wiki</strong></button><button id="close-navigation" class="icon-button close-navigation" aria-label="关闭导航">×</button></div><button id="new-page" class="button primary new-page">＋ 新建页面</button><form id="search-form" role="search"><label class="sr-only" for="search-input">搜索已发布页面</label><div class="search-wrap"><span aria-hidden="true">⌕</span><input id="search-input" type="search" placeholder="搜索已发布页面" maxlength="128" autocomplete="off"><button class="icon-button" type="submit" aria-label="执行搜索" title="搜索">↵</button></div></form><div class="list-heading"><button id="all-pages" class="text-button">全部页面</button><span id="list-count"></span></div><div id="page-list" class="page-list" aria-live="polite"></div><div class="sidebar-footer"><button id="data-page" class="button quiet">数据与恢复</button></div></aside><div class="workspace"><header class="topbar"><button id="open-navigation" class="icon-button open-navigation" aria-label="打开页面导航">☰</button><div id="breadcrumb" class="breadcrumb">知识库</div><div class="topbar-actions"><button id="logout" class="text-button">断开会话</button></div></header><div id="notice" class="notice" role="status" aria-live="polite" hidden></div><div id="readonly-banner" class="readonly-banner" hidden></div><div class="content-layout"><main id="main" class="main" tabindex="-1"></main><aside id="details" class="details" aria-label="版本信息" hidden></aside></div><footer class="workbench-footer"><span id="session-expiry"></span><span>资料保存在本机</span></footer></div></div>`;
  document.querySelector('#reading-home')!.addEventListener('click', goLibrary);
  const settings = button('阅读设置', () => { showReadingSettings(message => toast(message)); }, 'button quiet'); settings.id = 'reading-settings-open';
  document.querySelector('.topbar-actions')!.prepend(settings);
  const skip = el('a', 'skip-reading', '跳到主要内容'); skip.href = '#main';
  skip.onclick = event => { event.preventDefault(); main().focus(); }; root.prepend(skip);
  document.querySelector('#session-expiry')!.textContent = `会话有效至 ${date(session!.expiresAt)}`;
  const newPage = document.querySelector<HTMLButtonElement>('#new-page')!;
  newPage.disabled = !session!.writeEnabled;
  newPage.onclick = () => beginEdit(null);
  if (!session!.writeEnabled) {
    const banner = document.querySelector<HTMLElement>('#readonly-banner')!;
    banner.hidden = false;
    banner.textContent = `只读模式：${session!.writeDisabledReason ?? '写入门禁尚未开放。可以阅读和导出已发布内容。'}`;
  }
  document.querySelector('#open-navigation')!.addEventListener('click', () => setSidebar(true));
  document.querySelector('#close-navigation')!.addEventListener('click', () => setSidebar(false));
  document.querySelector('#drawer-shade')!.addEventListener('click', () => setSidebar(false));
  document.querySelector('#all-pages')!.addEventListener('click', goLibrary);
  document.querySelector('#search-form')!.addEventListener('submit', event => {
    event.preventDefault();
    const input = document.querySelector<HTMLInputElement>('#search-input')!;
    query = input.value.trim();
    if (!query) {
      input.value = '';
      goLibrary();
    } else void loadList(false, '', true);
  });
  document.querySelector('#data-page')!.addEventListener('click', showData);
  document.querySelector('#logout')!.addEventListener('click', async () => {
    if (busy) { toast('正在核实当前操作，请稍候。'); return; }
    persistDraft();
    if (!window.confirm('断开当前会话？本机草稿会保留，重新连接后可继续。')) return;
    try { await api.logout(); api.useSession(null); session = null; renderDisconnected('已断开连接', '本次会话已结束，已发布页面仍保存在本机。'); } catch (error) { showError(error); }
  });
  document.querySelector('#open-navigation')!.setAttribute('aria-controls', 'sidebar');
  setSidebar(false);
}
function setSidebar(open: boolean) {
  sidebarOpen = open;
  const sidebar = document.querySelector<HTMLElement>('#sidebar');
  const wasInside = sidebar?.contains(document.activeElement);
  sidebar?.classList.toggle('is-open', open);
  if (sidebar) sidebar.inert = window.innerWidth <= 1000 && !open;
  const workspace = document.querySelector<HTMLElement>('.workspace'); if (workspace) workspace.inert = window.innerWidth <= 1000 && open;
  const shade = document.querySelector<HTMLElement>('#drawer-shade');
  if (shade) shade.hidden = !open;
  document.querySelector('#open-navigation')?.setAttribute('aria-expanded', String(open));
  if (open) document.querySelector<HTMLInputElement>('#search-input')?.focus();
  else if (window.innerWidth <= 1000 && wasInside) document.querySelector<HTMLButtonElement>('#open-navigation')?.focus();
}
function connectionPanel(title: string, message: string) {
  destroyEditor();
  root.innerHTML = `<main class="connect-screen"><section class="connect-panel">
    <div class="brand"><span class="brand-mark" aria-hidden="true">W</span><strong>Office Wiki</strong></div>
    <h1></h1><p class="pair-instructions" role="status"></p></section></main>`;
  const panel = root.querySelector<HTMLElement>('.connect-panel')!;
  panel.querySelector('h1')!.textContent = title;
  panel.querySelector('p')!.textContent = message;
  return panel;
}
function renderDisconnected(title: string, reason: string) {
  const panel = connectionPanel(title, reason);
  panel.append(el('p', 'pair-next', '请回到 Office Wiki 窗口，点击“打开工作台”重新连接。'));
}
async function requestConnection() {
  const code = String(crypto.getRandomValues(new Uint32Array(1))[0] % 1_000_000).padStart(6, '0');
  const panel = connectionPanel('核对连接码', '请在 Office Wiki 窗口核对数字，一致后点击“允许连接”。');
  const digits = el('output', 'pair-code', code);
  digits.setAttribute('aria-label', '连接码 ' + code.split('').join(' '));
  panel.querySelector('h1')!.after(digits);
  try {
    await api.exchange('pair-' + code);
    await connect();
  } catch (error) {
    const denied = error instanceof ApiError && [401, 403, 410].includes(error.status);
    renderDisconnected('未能连接', denied ? '连接请求被拒绝或已过期。' : messageFor(error));
  }
}
async function connect() {
  session = await api.session(); api.useSession(session);
  renderShell(); renderEmpty(); await loadList();
  const route = readingRoute(location.hash);
  if (route) await openPage(route.itemId, route.revision);
  else if (readDraft(namespace(), null)) toast('发现尚未发布的新建草稿。点击“新建页面”可恢复。');
  try { if (readPendingImports(namespace()).length) toast('发现待核实的导入命令。请打开“数据与恢复”沿原命令核对，不要重新导入同一批文件。'); }
  catch { toast('本机导入记录需要核对，请打开“数据与恢复”。已发布页面仍可正常阅读。', true); }
}
async function loadList(append = false, successNotice = '', displaySearch = false) {
  if (displaySearch && busy) { toast('正在核实当前操作，请稍候。'); return; }
  const request = ++listRequest;
  let readingRequest = pageRequest;
  if (displaySearch) {
    persistDraft(); destroyEditor(); hideDetails(); setSidebar(false); mode = 'read'; draft = null;
    readingRequest = ++pageRequest;
    main().replaceChildren(el('p', 'loading-state', '正在搜索…'));
  }
  const container = document.querySelector<HTMLElement>('#page-list');
  if (!container) return;
  if (!append) container.replaceChildren(el('p', 'sidebar-message', '正在读取已发布页面…'));
  if (!append) { searchSnapshot = undefined; searchCursor = undefined; }
  try {
    const requestedQuery = query;
    const response = requestedQuery ? await api.search(requestedQuery, append ? pages.length : 0, 50, searchSnapshot, searchCursor) : await api.pages(append ? pages.length : 0);
    if (request !== listRequest) return;
    searchSnapshot = response.snapshotId; searchCursor = response.cursor;
    listIsSearch = Boolean(requestedQuery);
    pages = append ? [...pages, ...response.items] : response.items;
    hasMore = response.hasMore;
    renderList();
    if (displaySearch && readingRequest === pageRequest) renderSearchPage();
    if (successNotice) toast(successNotice);
  } catch (error) {
    if (request !== listRequest) return;
    container.replaceChildren(el('p', 'sidebar-message error-text', messageFor(error)), button('重新读取', () => loadList()));
    if (displaySearch && readingRequest === pageRequest) {
      const panel = el('section', 'search-reading-page');
      panel.append(el('h1', '', '搜索暂未完成'), el('p', 'error-text', messageFor(error)), button('重试搜索', () => loadList(false, '', true))); main().replaceChildren(panel);
    }
  }
}
function renderList() {
  const container = document.querySelector('#page-list');
  if (!container) return;
  container.replaceChildren();
  document.querySelector('#all-pages')!.textContent = query ? '清除搜索 · 全部页面' : '全部页面';
  document.querySelector('#list-count')!.textContent = `${pages.length}${hasMore ? '+' : ''}`;
  if (!pages.length && query) container.append(el('p', 'sidebar-message', '没有匹配页面'));
  for (const item of pages) {
    const link = el('a', `page-link ${page?.itemId === item.itemId ? 'active' : ''}`);
    link.href = readingHref(item.itemId, listIsSearch ? item.revision : undefined) || '#';
    link.append(el('span', 'page-link-title', item.title || '未命名页面'));
    link.append(el('span', 'page-link-meta', `版本 ${item.revision}`));
    if (query && item.snippet) link.append(el('span', 'page-snippet', item.snippet));
    const resultRevision = listIsSearch ? item.revision : undefined;
    link.addEventListener('click', event => { event.preventDefault(); void openPage(item.itemId, resultRevision); });
    container.append(link);
  }
  if (hasMore) container.append(button('加载更多', () => loadList(true, '', !!query && !!document.querySelector('.search-reading-page')), 'button quiet load-more'));
}
function renderSearchPage() {
  const content = el('section', 'search-reading-page');
  content.append(el('h1', '', `搜索“${query}”`));
  if (!pages.length) content.append(el('p', 'empty-catalog', '没有匹配的页面，试试标题或正文里的关键词。'));
  for (const item of pages) {
    const card = el('article', 'knowledge-entry');
    const link = el('a', 'knowledge-entry-title', item.title); link.href = readingHref(item.itemId, item.revision) || '#';
    link.onclick = event => { if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return; event.preventDefault(); void openPage(item.itemId, item.revision); };
    card.append(link, el('p', 'knowledge-entry-meta', `版本 ${item.revision} · ${date(item.updatedAt)}`));
    if (item.snippet) card.append(el('p', 'knowledge-excerpt', item.snippet));
    content.append(card);
  }
  if (hasMore) content.append(button('加载更多搜索结果', () => loadList(true, '', true)));
  main().replaceChildren(content); document.querySelector('#breadcrumb')!.textContent = `知识库 / 搜索 / ${query}`;
}
function main() { return document.querySelector<HTMLElement>('#main')!; }
function hideDetails() {
  detailsOpen = false;
  const details = document.querySelector<HTMLElement>('#details');
  if (details) details.hidden = true;
}
function goLibrary() {
  if (busy) { toast('正在核实当前操作，请稍候。'); return; }
  persistDraft(); ++pageRequest; mode = 'read'; draft = null; page = null; currentHead = null; setSidebar(false);
  query = ''; document.querySelector<HTMLInputElement>('#search-input')!.value = '';
  history.replaceState(null, '', location.pathname); renderEmpty(); void loadList();
}
function showData() {
  if (busy) { toast('正在核实当前操作，请稍候。'); return; }
  persistDraft(); mode = 'data'; draft = null; setSidebar(false);
  history.replaceState(null, '', location.pathname);
  void renderData();
}
function renderEmpty() {
  destroyEditor(); hideDetails();
  document.querySelector('#breadcrumb')!.textContent = '知识库';
  mountLibrary(main(), {
    api, namespace: namespace(), writable: session!.writeEnabled,
    open: (id, revision) => { void openPage(id, revision); },
    create: () => beginEdit(null), importFiles: showData,
  });
}
async function openPage(id: string, revision?: string | number) {
  if (busy) { toast('正在核实当前操作，请稍候。'); return; }
  persistDraft();
  const request = ++pageRequest;
  destroyEditor(); setSidebar(false); hideDetails();
  mode = 'read'; draft = null; conflict = false;
  main().replaceChildren(el('p', 'loading-state', '正在读取页面…'));
  try {
    const loaded = await api.page(id, revision);
    if (request !== pageRequest) return;
    const latest = revision === undefined ? loaded : await api.page(id);
    if (request !== pageRequest) return;
    page = loaded; currentHead = latest;
    try { rememberRead(namespace(), loaded); } catch { toast('当前浏览器无法保存最近阅读记录，正文仍可正常阅读。'); }
    history.replaceState(null, '', `#page/${encodeURIComponent(id)}?revision=${loaded.revision}`);
    renderReading(); renderList();
  } catch (error) {
    if (request !== pageRequest) return;
    const panel = el('section', 'empty-state');
    panel.append(el('h1', '', '暂时无法读取页面'), el('p', '', messageFor(error)), button('重新读取', () => openPage(id, revision)));
    main().replaceChildren(panel);
  }
}
function renderReading() {
  destroyEditor();
  if (!page) { renderEmpty(); return; }
  const historical = currentHead?.revision !== page.revision;
  document.querySelector('#breadcrumb')!.textContent = `${session!.scope.label} / ${page.title}`;
  const article = el('article', 'page-article');
  const top = el('div', 'page-toolbar');
  top.append(el('span', 'eyebrow', historical ? '历史版本 · 只读' : '已发布页面'));
  const actions = el('div', 'action-group');
  const favorite = button(readLocalReading(namespace()).favorites.includes(page.itemId) ? '★ 已收藏' : '☆ 收藏', () => {
    if (!page) return; const selected = toggleFavorite(namespace(), page.itemId); favorite.textContent = selected ? '★ 已收藏' : '☆ 收藏'; favorite.setAttribute('aria-pressed', String(selected));
  }, 'button quiet'); favorite.id = 'favorite-page'; favorite.setAttribute('aria-pressed', String(readLocalReading(namespace()).favorites.includes(page.itemId)));
  const edit = button(historical ? '编辑最新版本' : '编辑页面', async () => {
    if (historical) { await openPage(page!.itemId); }
    beginEdit(currentHead);
  }, 'button primary'); edit.disabled = !session!.writeEnabled;
  actions.append(favorite, button('导出 Markdown', exportPage), button('版本记录', toggleDetails, 'button quiet'), edit); top.append(actions);
  article.append(top, el('h1', 'page-title', page.title), el('div', 'page-meta', `${session!.scope.label} · 版本 ${page.revision} · ${date(page.updatedAt)}`));
  if (historical) article.append(button('回到最新版本', () => openPage(page!.itemId), 'text-button back-current'));
  const saved = readDraft(namespace(), page.itemId);
  if (saved) {
    const banner = el('div', 'draft-banner');
    banner.append(el('span', '', saved.pending ? '这页有发布结果待核实的本机草稿。' : '这页有尚未发布的本机草稿。'), button('恢复草稿', () => beginEdit(currentHead), 'text-button'));
    article.append(banner);
  }
  const body = el('div', 'markdown-body');
  if (page.body) body.append(renderMarkdown(page.body)); else body.append(el('p', 'subtle', '这一版本没有正文。'));
  bindInternalPageLinks(body, id => { void openPage(id); });
  bindAttachmentDownloads(body, page.itemId, page.revision, [], message => toast(message, true));
  const attachments = el('section');
  const backlinks = el('section');
  const context = el('section');
  article.append(mountReadingContents(body), body, context, attachments, backlinks); main().replaceChildren(article);
  mountPageContext(context, { api, page, open: (id, revision) => { void openPage(id, revision); } });
  mountAttachments(attachments, { api, page, messageFor });
  mountBacklinks(backlinks, { api, itemId: page.itemId, historical, navigate: id => { void openPage(id); }, messageFor });
}
async function exportPage() {
  if (!page) return;
  const selected = page;
  const blob = await api.export(selected);
  const url = URL.createObjectURL(blob);
  const anchor = el('a');
  anchor.href = url;
  anchor.download = `${selected.title.replace(/[<>:"/\\|?*\x00-\x1f]/g, '_').slice(0, 100) || '页面'}-v${selected.revision}.md`;
  anchor.click(); setTimeout(() => URL.revokeObjectURL(url), 1000);
  toast('已导出选定版本的 Markdown。它不包含全部历史、权限和完整备份。');
}
async function toggleDetails() {
  if (!page) return;
  detailsOpen = !detailsOpen;
  const target = document.querySelector<HTMLElement>('#details')!;
  target.hidden = !detailsOpen;
  if (!detailsOpen) return;
  const id = page.itemId;
  target.replaceChildren(el('h2', '', '版本记录'), el('p', 'subtle', '正在读取…'));
  try {
    const response = await api.versions(id);
    if (page?.itemId !== id || !detailsOpen) return;
    target.replaceChildren();
    const header = el('div', 'details-heading'); header.append(el('h2', '', '版本记录'), button('×', toggleDetails, 'icon-button')); header.lastElementChild?.setAttribute('aria-label', '收起版本记录');
    target.append(header, el('p', 'field-help', '每次发布产生不可变版本。查看历史不会改动当前页面。'));
    for (const version of response.items) {
      const item = button('', () => openPage(id, version.revision), `version-button ${page.revision === version.revision ? 'selected' : ''}`);
      item.append(el('strong', '', `版本 ${version.revision}${currentHead?.revision === version.revision ? ' · 当前' : ''}`), el('span', '', date(version.updatedAt)));
      target.append(item);
    }
    const identity = el('dl', 'identity-details');
    for (const [label, value] of [['稳定标识', page.itemId], ['页面 key', page.key], ['内容哈希', page.contentHash]]) identity.append(el('dt', '', label), el('dd', '', value));
    target.append(identity);
  } catch (error) { target.replaceChildren(el('h2', '', '版本记录'), el('p', 'error-text', messageFor(error)), button('重试', () => { detailsOpen = false; return toggleDetails(); })); }
}
function beginEdit(base: Page | null) {
  if (!session?.writeEnabled) return;
  if (busy) { toast('正在核实当前操作，请稍候。'); return; }
  persistDraft();
  ++pageRequest;
  currentHead = base; page = base;
  draft = readDraft(namespace(), base?.itemId ?? null) ?? draftFromPage(base);
  conflict = !!base && draft.expectedHeadEtag !== base.headEtag;
  mode = 'edit'; previewMode = false; setSidebar(false); hideDetails();
  if (base) history.replaceState(null, '', `#page/${encodeURIComponent(base.itemId)}`);
  else history.replaceState(null, '', location.pathname);
  renderEditor();
  if (draft.pending) void checkReceipt();
}
function renderEditor() {
  destroyEditor();
  if (!draft) return;
  document.querySelector('#breadcrumb')!.textContent = `${session!.scope.label} / ${draft.itemId ? '编辑草稿' : '新建草稿'}`;
  const container = el('section', 'editor-page');
  const toolbar = el('div', 'page-toolbar'); toolbar.append(el('span', 'eyebrow', draft.itemId ? '编辑草稿 · 尚未发布' : '新建草稿 · 尚未发布'));
  const actions = el('div', 'action-group');
  const back = button('返回阅读', () => { if (busy) return; persistDraft(); mode = 'read'; draft = null; if (page) renderReading(); else renderEmpty(); }); back.disabled = busy;
  actions.append(back);
  const previewButton = button('查看变更', requestPreview, 'button primary'); previewButton.id = 'preview-button'; previewButton.disabled = busy || !!draft.pending || conflict;
  actions.append(previewButton); toolbar.append(actions);
  container.append(toolbar);
  if (draft.pending) {
    const pending = el('div', 'state-panel warning');
    pending.append(el('strong', '', '发布结果待核实'), el('p', '', '响应未确认，草稿和原命令已保留。核对完成前不会生成新发布命令。'), el('code', 'command-id', draft.pending.commandId));
    const retry = button('再次核对收据', checkReceipt); retry.disabled = busy;
    const replay = button('按原命令重试发布', retryPending, 'button quiet'); replay.disabled = busy;
    pending.append(retry, replay); container.append(pending);
  } else if (conflict) {
    const warning = el('div', 'state-panel warning');
    warning.append(el('strong', '', '页面已有新版本'), el('p', '', '你的草稿已保留，没有覆盖最新内容。读取最新版本后重新比较，再决定发布。'), button('读取最新版本并重新比较', rebaseAndPreview));
    container.append(warning);
  }
  const titleLabel = el('label', 'field-label', '页面标题'); titleLabel.htmlFor = 'page-title-input';
  const title = el('input', 'title-input'); title.id = 'page-title-input'; title.value = draft.title; title.placeholder = '为这页知识起个名字'; title.maxLength = 500; title.disabled = !!draft.pending || busy;
  title.addEventListener('input', () => { if (draft) { draft.title = title.value; persistDraft(); } });
  const tabs = el('div', 'editor-tabs');
  const sourceButton = button('Markdown 原文', () => { previewMode = false; renderEditor(); }, `tab-button ${!previewMode ? 'selected' : ''}`);
  const renderedButton = button('阅读预览', () => { previewMode = true; renderEditor(); }, `tab-button ${previewMode ? 'selected' : ''}`);
  sourceButton.setAttribute('aria-pressed', String(!previewMode)); renderedButton.setAttribute('aria-pressed', String(previewMode));
  tabs.append(sourceButton, renderedButton);
  const editorTools = el('div', 'editor-tools');
  const insertLink = button('插入页面链接', openPageLinkPicker); insertLink.id = 'insert-page-link';
  insertLink.disabled = true;
  editorTools.append(insertLink, el('span', 'field-help', previewMode ? '返回 Markdown 原文后可插入页面链接。' : '插入到当前光标或选区；确认发布后生效。'));
  container.append(titleLabel, title, editorTools, tabs);
  const host = el('div', previewMode ? 'markdown-body editor-preview' : 'editor-host');
  container.append(host);
  const footer = el('div', 'editor-footer'); const state = el('span', 'draft-status', draft.pending ? '发布结果待核实 · 草稿已保留' : '草稿只暂存于当前浏览器，不进入搜索与 Agent 复用。'); state.id = 'draft-status';
  footer.append(state, button('暂存草稿', () => persistDraft(false), 'text-button'));
  container.append(footer, el('p', 'field-help', 'Markdown 正文最多 500,000 字符。HTML、图片和嵌入内容不会执行或自动加载。'));
  const attachmentHost = el('section'); container.append(attachmentHost);
  main().replaceChildren(container);
  if (previewMode) {
    host.append(renderMarkdown(draft.body));
    bindInternalPageLinks(host, id => { void openPage(id); });
    bindAttachmentDownloads(host, draft.itemId, conflict ? undefined : currentHead?.revision, draft.uploads ?? [], message => toast(message, true));
    mountDraftAttachments(attachmentHost, draft, null);
  }
  else {
    const editingDraft = draft;
    host.append(el('p', 'field-help editor-loading', '正在加载 Markdown 编辑器…'));
    void import('./editor').then(({ createEditor }) => {
      if (!host.isConnected || draft !== editingDraft) return;
      host.replaceChildren();
      editor = createEditor(host, editingDraft.body, !editingDraft.pending && !busy, body => {
        if (draft === editingDraft) { draft.body = body; persistDraft(); }
      });
      insertLink.disabled = !session?.writeEnabled || !!editingDraft.pending || busy;
      mountDraftAttachments(attachmentHost, editingDraft, editor);
    }).catch(() => {
      if (host.isConnected) host.replaceChildren(el('p', 'error-text editor-loading', '编辑器未能加载。草稿仍保留，请重新打开编辑。'));
    });
  }
}
function openPageLinkPicker() {
  if (!draft || !editor || !session?.writeEnabled || busy || draft.pending || previewMode) return;
  const editingDraft = draft;
  const editingView = editor;
  const selection = editingView.state.selection.main;
  const canSelect = () => mode === 'edit' && draft === editingDraft && editor === editingView && !!session?.writeEnabled && !busy && !editingDraft.pending && !previewMode;
  const dialog = showPageLinkPicker({
    api, canSelect, messageFor,
    onClose: () => { if (pageLinkPicker === dialog) pageLinkPicker = null; },
    onSelect: item => {
      if (!canSelect()) return;
      const insert = pageLinkMarkdown(item);
      if (editingDraft.body.length - (selection.to - selection.from) + insert.length > 500000) {
        toast('插入链接后正文将超过 500,000 字符。请先缩短正文。', true); editingView.focus(); return;
      }
      editingView.dispatch({ changes: { from: selection.from, to: selection.to, insert }, selection: { anchor: selection.from + insert.length } });
      editingView.focus();
      toast('页面链接已插入本机草稿，确认发布后才更新反向链接。');
    },
  });
  pageLinkPicker = dialog;
}
function mountDraftAttachments(host: HTMLElement, editingDraft: Draft, editingView: EditorView | null) {
  const canChange = () => mode === 'edit' && draft === editingDraft && editingView !== null && editor === editingView && !!session?.writeEnabled && !busy && !editingDraft.pending && !previewMode;
  attachmentPanelDispose = mountUploadPanel(host, {
    api, draft: editingDraft, canChange, messageFor,
    onUploaded: upload => {
      if (!canChange()) return;
      editingDraft.uploads = [...(editingDraft.uploads ?? []).filter(item => item.uploadId !== upload.uploadId), upload];
      persistDraft();
    },
    onInsert: upload => {
      if (!canChange() || !editingView || uploadUnavailable(upload)) return;
      const insert = attachmentMarkdown(upload); const selection = editingView.state.selection.main;
      if (editingDraft.body.length - (selection.to - selection.from) + insert.length > 500000) { toast('插入附件链接后正文将超过 500,000 字符。请先缩短正文。', true); return; }
      editingView.dispatch({ changes: { from: selection.from, to: selection.to, insert }, selection: { anchor: selection.from + insert.length } });
      editingView.focus(); toast('附件链接已插入本机草稿。查看变更并确认发布后，才成为页面版本的附件。');
    },
    onRemove: uploadId => {
      if (!canChange()) return;
      editingDraft.uploads = editingDraft.uploads?.filter(upload => upload.uploadId !== uploadId); persistDraft();
    },
  });
}
async function requestPreview() {
  if (!draft || busy || draft.pending) return;
  if (!draft.title.trim()) { toast('请先填写页面标题。', true); document.querySelector<HTMLInputElement>('#page-title-input')?.focus(); return; }
  if (draft.body.length > 500000) { toast('正文过长，请缩短内容后再查看变更。', true); return; }
  if (hasVersionedAttachmentLink(draft.body)) { toast('正文中的附件链接不能带 revision 等查询参数。请使用上传时插入的稳定附件链接，版本只用于下载。', true); return; }
  const uploads = referencedUploads(draft);
  if (uploads.some(upload => uploadUnavailable(upload))) {
    toast('草稿引用的暂存附件已失效。正文仍保留；请删除或替换旧链接，并重新上传文件后再查看变更。', true); return;
  }
  const input: PreviewInput = { commandId: crypto.randomUUID(), itemId: draft.itemId, expectedHeadEtag: draft.expectedHeadEtag, title: draft.title, body: draft.body, ...(uploads.length ? { uploadIds: uploads.map(upload => upload.uploadId) } : {}) };
  if (new TextEncoder().encode(JSON.stringify(input)).byteLength > 1000000) { toast('本次正文与引用信息超过发布请求上限，请缩短内容后再查看变更。', true); return; }
  persistDraft(); busy = true; renderEditor();
  try {
    const preview = await api.preview(input);
    busy = false; renderEditor(); showPreview(preview);
  } catch (error) {
    busy = false;
    if (error instanceof ApiError && error.status === 409) conflict = true;
    if (error instanceof ApiError && error.status === 410 && uploads.length) {
      uploads.forEach((upload: DraftUpload) => { upload.invalidated = true; }); persistDraft(); renderEditor();
      toast('暂存附件已过期或不属于当前服务会话。草稿正文没有删除，请重新上传并替换旧链接。', true);
    } else { renderEditor(); showError(error); }
  }
}
function showPreview(preview: Preview) {
  const dialog = el('dialog', 'preview-dialog');
  const header = el('div', 'dialog-heading'); header.append(el('div', '', ''), button('×', () => dialog.close(), 'icon-button')); header.lastElementChild?.setAttribute('aria-label', '关闭变更确认');
  header.firstElementChild!.append(el('span', 'eyebrow', '发布前的最后一步'), el('h2', '', '确认这份变更'));
  const introduction = el('p', 'field-help', `旧版本：${preview.before ? `版本 ${preview.before.revision}` : '新建页面'} → 新的已发布版本。确认只提交本次预览绑定的内容。`);
  const titleDiff = el('div', 'title-diff');
  titleDiff.append(el('span', 'field-label', '标题'));
  if (preview.before?.title !== preview.after.title) {
    if (preview.before) titleDiff.append(el('del', '', preview.before.title));
    titleDiff.append(el('ins', '', preview.after.title));
  } else titleDiff.append(el('span', '', preview.after.title));
  const changes = renderDiff(preview.before?.body ?? '', preview.after.body);
  const audit = el('details', 'preview-identity'); audit.append(el('summary', '', '查看发布绑定信息'));
  audit.append(el('p', '', `目标页面：${preview.itemId}`), el('p', '', `命令：${preview.commandId}`), el('p', '', `内容哈希：${preview.targetHash}`), el('p', '', `确认有效至：${date(preview.expiresAt)}`));
  const footer = el('div', 'dialog-footer');
  footer.append(button('返回编辑', () => dialog.close()));
  const commit = button('确认发布', async () => {
    if (busy || !draft) return;
    commit.disabled = true;
    draft.pending = { previewId: preview.previewId, commandId: preview.commandId, targetHash: preview.targetHash };
    persistDraft(); dialog.close(); await submitPending();
  }, 'button primary');
  footer.append(commit); dialog.append(header, introduction, titleDiff, changes);
  if (preview.after.attachments !== undefined) dialog.append(attachmentConfirmation(preview.after.attachments));
  dialog.append(audit, footer);
  dialog.addEventListener('close', () => dialog.remove()); document.body.append(dialog); dialog.showModal();
}
async function rebaseAndPreview() {
  if (!draft?.itemId || busy || draft.pending) return;
  busy = true; renderEditor();
  try {
    const latest = await api.page(draft.itemId);
    currentHead = latest; page = latest;
    draft.expectedHeadEtag = latest.headEtag; draft.baseTitle = latest.title; draft.baseBody = latest.body;
    conflict = false; persistDraft(); busy = false;
    await requestPreview();
  } catch (error) { busy = false; renderEditor(); showError(error); }
}
async function submitPending() {
  if (!draft?.pending || busy) return;
  const pending = { ...draft.pending };
  busy = true; renderEditor();
  try { await complete(await api.commit(pending)); }
  catch (error) {
    busy = false;
    if (error instanceof ApiError && error.status === 409) {
      delete draft?.pending; conflict = true; persistDraft(); renderEditor(); showError(error);
    } else {
      renderEditor();
      toast('发布响应尚未确认。正在使用原命令核对收据，不会另建页面或覆盖。', true);
      await checkReceipt();
    }
  }
}
async function checkReceipt() {
  if (!draft?.pending || busy) return;
  const commandId = draft.pending.commandId;
  busy = true; renderEditor();
  try { await complete(await api.receipt(commandId)); }
  catch (error) {
    busy = false; renderEditor();
    if (error instanceof ApiError && error.status === 404) toast('暂未找到这条命令的完成收据。结果仍待核实；可稍后再核对，或按原命令重试。', true);
    else showError(error);
  }
}
async function retryPending() {
  if (!draft?.pending || busy) return;
  if (!window.confirm('将重试同一条已确认的发布命令，不会创建新命令。继续？')) return;
  await submitPending();
}
async function complete(receipt: Receipt) {
  if (!draft?.pending || receipt.commandId !== draft.pending.commandId || receipt.status !== 'COMPLETED') throw new Error('Unexpected receipt');
  try { removeDraft(namespace(), draft.itemId); } catch { /* Keep the pending draft recoverable if browser storage is unavailable. */ }
  busy = false; draft = null; conflict = false; mode = 'read';
  page = receipt.page; currentHead = receipt.page;
  history.replaceState(null, '', `#page/${encodeURIComponent(page.itemId)}`);
  renderReading(); toast(`已发布 · 版本 ${page.revision}`); await loadList();
}
async function renderData() {
  const view = ++pageRequest; const viewSession = session!;
  destroyEditor(); hideDetails();
  document.querySelector('#breadcrumb')!.textContent = '数据与恢复';
  const content = el('section', 'data-page');
  const ownsDataView = () => view === pageRequest && mode === 'data' && session === viewSession && content.isConnected;
  let backupCreating = false; let backupReadRequest = 0;
  content.append(el('h1', '', '数据与恢复'));
  const location = el('details', 'data-section');
  location.append(el('summary', '', '本机数据目录'), el('code', 'data-path', session!.dataDirectory));
  const backup = el('section', 'data-section'); const heading = el('div', 'page-toolbar'); heading.append(el('h2', '', '完整备份'));
  const create = button('生成完整备份', async () => {
    if (!ownsDataView() || backupCreating) return;
    if (busy) { toast('正在核实当前操作，请稍候。'); return; }
    backupCreating = true;
    create.disabled = true; create.textContent = '正在生成…';
    try {
      const result = await api.createBackup();
      if (!ownsDataView()) return;
      toast(result.status === 'FAILED' ? `备份失败：${result.error ?? '请检查服务状态'}` : '备份请求已完成，正在读取实际状态。', result.status === 'FAILED');
      await refreshBackups();
    } catch (error) { if (ownsDataView()) showError(error); }
    finally { backupCreating = false; if (ownsDataView()) { create.disabled = !viewSession.writeEnabled || busy; create.textContent = '生成完整备份'; } }
  }); create.disabled = !viewSession.writeEnabled || busy;
  heading.append(create); backup.append(heading, el('p', 'field-help', '备份不等于已验证恢复。下方只展示服务实际返回的状态与路径。'));
  const results = el('div', 'backup-results'); results.append(el('p', 'subtle', '正在读取备份记录…')); backup.append(results);
  const exportPanel = el('section'); const importPanel = el('section');
  content.append(importPanel, exportPanel, backup, location); main().replaceChildren(content);
  const stopExport = mountExportPanel(exportPanel, { api, messageFor });
  const stopImport = mountImportPanel(importPanel, { api, session: viewSession, messageFor, setBusy: value => { busy = value; if (ownsDataView()) create.disabled = !viewSession.writeEnabled || value || backupCreating; }, onImported: () => { query = ''; document.querySelector<HTMLInputElement>('#search-input')!.value = ''; void loadList(); }, navigate: id => { void openPage(id); } });
  portableDispose = () => { stopExport(); stopImport(); };
  async function refreshBackups() {
    if (!ownsDataView()) return;
    const request = ++backupReadRequest; results.replaceChildren(el('p', 'subtle', '正在读取备份记录…'));
    try {
      const result = await api.backups();
      if (!ownsDataView() || request !== backupReadRequest) return;
      renderBackups(results, result);
    } catch (error) {
      if (!ownsDataView() || request !== backupReadRequest) return;
      results.replaceChildren(el('p', 'error-text', messageFor(error)), button('重新读取备份状态', refreshBackups));
    }
  }
  await refreshBackups();
}
function renderBackups(target: HTMLElement, result: BackupList) {
  target.replaceChildren();
  if (!result.items.length) target.append(el('p', 'subtle', '当前没有备份记录。生成备份后，仍需在另一个隔离目录完成恢复验证。'));
  for (const item of result.items) {
    const record = el('div', 'backup-record');
    const labels: Record<string, string> = { COMPLETED: '备份已完成', COMPLETE: '备份已完成', FAILED: '备份失败', RUNNING: '备份进行中', VERIFIED: '恢复已验证', READY: '备份已就绪' };
    record.append(el('strong', '', labels[item.status ?? ''] ?? item.status ?? '状态未提供'), el('span', 'subtle', date(item.createdAt)));
    if (item.path) record.append(el('code', 'data-path', item.path));
    record.append(el('p', 'field-help', item.verifiedAt ? `服务记录的验证时间：${date(item.verifiedAt)}` : '尚无服务提供的恢复验证时间。'));
    if (item.error) record.append(el('p', 'error-text', item.error));
    target.append(record);
  }
  const recovery = el('section', 'recovery-instructions'); recovery.append(el('h3', '', '离线恢复说明'));
  const instructions = Array.isArray(result.restoreInstructions) ? result.restoreInstructions.join('\n') : result.restoreInstructions;
  recovery.append(el('p', 'preserve-lines', instructions || '服务尚未提供恢复步骤。不要覆盖正在运行的数据目录；先停服务，恢复到新的隔离目录并验证后，再决定是否切换。'));
  target.append(recovery);
}

window.addEventListener('hashchange', () => { const route = readingRoute(location.hash); if (session && route) void openPage(route.itemId, route.revision); });
window.addEventListener('beforeunload', event => { persistDraft(); if (storageFailed && draft) { event.preventDefault(); event.returnValue = ''; } });
window.addEventListener('keydown', event => {
  if (event.key === 'Escape' && sidebarOpen) setSidebar(false);
  if (event.key === 'Tab' && sidebarOpen && window.innerWidth <= 1000) {
    const focusable = [...document.querySelectorAll<HTMLElement>('#sidebar button:not(:disabled), #sidebar input:not(:disabled), #sidebar select:not(:disabled), #sidebar summary, #sidebar a[href]')].filter(item => {
      const closed = item.closest('details:not([open])');
      return !item.closest('[hidden]') && (!closed || item.tagName === 'SUMMARY' && item.parentElement === closed);
    });
    const first = focusable[0]; const last = focusable.at(-1);
    if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last?.focus(); }
    else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first?.focus(); }
  }
  if ((event.ctrlKey || event.metaKey) && event.key === 's' && mode === 'edit') { event.preventDefault(); persistDraft(false); }
});
window.addEventListener('resize', () => { if (session) setSidebar(sidebarOpen); });

applyPreferences(readPreferences());
root.replaceChildren(el('p', 'initial-loading', '正在连接本地 Wiki…'));
void connect().catch(error => {
  if (error instanceof ApiError && error.status === 401) void requestConnection();
  else renderDisconnected('未能连接', messageFor(error));
});
