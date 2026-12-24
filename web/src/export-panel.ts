import { MAX_CONTENT_PAGES } from './api';
import type { Page, WikiApi } from './api';

function node<K extends keyof HTMLElementTagNameMap>(tag: K, className = '', text?: string): HTMLElementTagNameMap[K] {
  const element = document.createElement(tag); element.className = className;
  if (text !== undefined) element.textContent = text; return element;
}
function action(label: string, callback: () => void, className = 'button') {
  const button = node('button', className, label); button.type = 'button'; button.addEventListener('click', callback); return button;
}

export function mountExportPanel(target: HTMLElement, options: { api: Pick<WikiApi, 'pages' | 'versions' | 'exportPages'>; messageFor: (error: unknown) => string }): () => void {
  target.classList.add('data-section', 'portable-export');
  target.append(node('h2', '', '批量导出 ZIP'), node('p', 'field-help', '明确选择页面和版本，再导出 Markdown、已引用附件与映射清单。最多 100 页、实际内容 50 MiB、单附件 32 MiB、1,000 条目。内容包不包含完整历史、ACL 和作者身份；完整备份仍是独立能力。'));
  const list = node('div', 'export-page-list'); list.setAttribute('aria-live', 'polite');
  const summary = node('div', 'export-selection'); summary.setAttribute('aria-live', 'polite');
  const controls = node('div', 'portable-actions');
  const download = action('导出所选版本 ZIP', () => { void exportSelected(); }, 'button primary');
  const clear = action('清空选择', () => { selected.clear(); renderRows(); update(); });
  const status = node('p', 'field-help portable-status'); status.setAttribute('role', 'status');
  controls.append(download, clear); target.append(list, summary, controls, status);
  let pages: Page[] = []; let hasMore = false; let loading = false; let exporting = false; let disposed = false; let listRequest = 0;
  let exportController: AbortController | null = null;
  const selected = new Map<string, Page>(); const chosen = new Map<string, Page>(); const versions = new Map<string, Page[]>();
  function alive() { return !disposed && target.isConnected; }
  function update() {
    download.disabled = !selected.size || exporting || loading;
    clear.disabled = !selected.size || exporting;
    download.textContent = exporting ? '正在生成 ZIP…' : '导出所选版本 ZIP';
    summary.replaceChildren(node('strong', '', '已选 ' + selected.size + ' / ' + MAX_CONTENT_PAGES + ' 页'));
    if (!selected.size) summary.append(node('p', 'field-help', '尚未选择页面。每个勾选项固定为下方明确显示的版本，不会自动改成更新版本。'));
    else {
      const items = node('ul', 'selected-version-list');
      for (const item of selected.values()) items.append(node('li', '', item.title + ' · 版本 ' + item.revision + ' · ' + item.itemId));
      summary.append(items);
    }
    for (const checkbox of list.querySelectorAll<HTMLInputElement>('input[type=checkbox]')) checkbox.disabled = exporting || (selected.size >= MAX_CONTENT_PAGES && !checkbox.checked);
    for (const select of list.querySelectorAll<HTMLSelectElement>('select')) select.disabled = exporting;
    for (const button of list.querySelectorAll<HTMLButtonElement>('button')) {
      button.disabled = exporting || button.dataset.loading === 'true' || (button.classList.contains('load-more') && loading);
      if (button.classList.contains('load-more')) button.textContent = loading ? '正在读取…' : '加载更多可导出页面';
    }
  }
  function renderRows() {
    list.replaceChildren();
    if (!pages.length) list.append(node('p', 'field-help', '当前主题没有可导出的已发布页面。'));
    for (const item of pages) {
      const row = node('div', 'export-page-row');
      const label = node('label', 'export-page-choice');
      const checkbox = node('input'); checkbox.type = 'checkbox'; checkbox.checked = selected.has(item.itemId);
      const text = node('span'); text.append(node('strong', '', item.title || '未命名页面'), node('span', 'page-reference-meta', 'key：' + item.key), node('span', 'page-reference-id', 'ID：' + item.itemId)); label.append(checkbox, text);
      const versionControls = node('div', 'export-version-controls');
      const versionLabel = node('label', 'field-label', '导出版本'); const select = node('select');
      select.id = 'export-version-' + encodeURIComponent(item.itemId); versionLabel.htmlFor = select.id;
      function fillVersions() {
        const available = new Map<string, Page>();
        for (const version of [item, ...(versions.get(item.itemId) ?? []), ...(chosen.has(item.itemId) ? [chosen.get(item.itemId)!] : [])]) available.set(String(version.revision), version);
        select.replaceChildren();
        for (const version of available.values()) {
          const option = node('option', '', '版本 ' + version.revision + (version.revision === item.revision ? ' · 当前可见' : ' · 历史'));
          option.value = String(version.revision); select.append(option);
        }
        const current = chosen.get(item.itemId) ?? selected.get(item.itemId) ?? item;
        chosen.set(item.itemId, current); select.value = String(current.revision);
        select.onchange = () => {
          const version = available.get(select.value);
          if (!version || exporting) return;
          chosen.set(item.itemId, version);
          if (selected.has(item.itemId)) selected.set(item.itemId, version);
          update();
        };
      }
      const loadVersions = action('读取历史版本', () => { void readVersions(); }, 'text-button');
      async function readVersions() {
        if (loadVersions.dataset.loading === 'true' || exporting) return;
        loadVersions.dataset.loading = 'true'; loadVersions.textContent = '正在读取版本…'; update();
        try {
          const found = await options.api.versions(item.itemId);
          if (!alive() || !row.isConnected) return;
          if (found.items.some(version => version.itemId !== item.itemId)) throw new Error('版本不属于当前页面');
          versions.set(item.itemId, found.items); fillVersions(); status.textContent = '版本已读取。请明确选择要带走的版本。';
        } catch (error) { if (alive() && row.isConnected) status.textContent = options.messageFor(error); }
        finally { if (row.isConnected) { delete loadVersions.dataset.loading; loadVersions.textContent = '读取历史版本'; update(); } }
      }
      checkbox.addEventListener('change', () => {
        if (exporting) return;
        if (checkbox.checked && selected.size < MAX_CONTENT_PAGES) selected.set(item.itemId, chosen.get(item.itemId) ?? item);
        else { selected.delete(item.itemId); checkbox.checked = false; }
        update();
      });
      fillVersions(); versionControls.append(versionLabel, select, loadVersions); row.append(label, versionControls); list.append(row);
    }
    if (hasMore) list.append(action(loading ? '正在读取…' : '加载更多可导出页面', () => { void loadPages(true); }, 'button quiet load-more'));
  }
  async function loadPages(append = false) {
    if (append && loading) return;
    const request = ++listRequest; loading = true; list.setAttribute('aria-busy', 'true');
    if (!append) list.replaceChildren(node('p', 'field-help', '正在读取可导出的已发布页面…'));
    update();
    try {
      const found = await options.api.pages(append ? pages.length : 0, 50);
      if (!alive() || request !== listRequest) return;
      pages = append ? [...pages, ...found.items] : found.items; hasMore = found.hasMore; renderRows();
    } catch (error) {
      if (!alive() || request !== listRequest) return;
      list.replaceChildren(node('p', 'error-text', options.messageFor(error)), action('重新读取导出页面', () => { void loadPages(); }));
    } finally { if (alive() && request === listRequest) { loading = false; list.setAttribute('aria-busy', 'false'); update(); } }
  }
  async function exportSelected() {
    if (!selected.size || selected.size > MAX_CONTENT_PAGES || exporting) return;
    const exact = [...selected.values()].map(item => ({ itemId: item.itemId, revision: item.revision }));
    exporting = true; exportController = new AbortController(); const signal = exportController.signal;
    status.textContent = '正在核对所选版本与附件，尚未生成下载。'; update();
    try {
      const blob = await options.api.exportPages(exact, signal);
      if (!alive() || signal.aborted) return;
      const url = URL.createObjectURL(blob); const link = node('a'); link.href = url; link.download = 'wiki-content.zip';
      link.click(); setTimeout(() => URL.revokeObjectURL(url), 1000);
      status.textContent = '服务已生成 ZIP 并交给浏览器下载。请查看浏览器下载记录；这不是完整备份。';
    } catch (error) { if (alive() && !signal.aborted) status.textContent = options.messageFor(error); }
    finally { if (alive()) { exporting = false; exportController = null; update(); } }
  }
  void loadPages();
  return () => { disposed = true; ++listRequest; exportController?.abort(); };
}
