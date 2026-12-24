import { MAX_ATTACHMENT_BYTES } from './api';
import type { Attachment, Page, Revision, WikiApi } from './api';
import { snapshotUpload } from './drafts';
import type { Draft, DraftUpload } from './drafts';
import { markdownLinkDestinations } from './markdown';
import { internalPageId } from './page-links';
import { loadBackground, MAX_BACKGROUND_BYTES } from './reading-preferences';

function node<K extends keyof HTMLElementTagNameMap>(tag: K, className = '', text?: string): HTMLElementTagNameMap[K] {
  const element = document.createElement(tag); element.className = className;
  if (text !== undefined) element.textContent = text;
  return element;
}
function action(label: string, callback: () => void, className = 'button') {
  const button = node('button', className, label); button.type = 'button'; button.addEventListener('click', callback); return button;
}
export function attachmentReference(href: string): { itemId: string; id: string; page?: number } | null {
  const match = /^\/ui\/api\/pages\/([^/?#]+)\/attachments\/([^/?#]+)(?:#page=([1-9]|[1-9][0-9]|1[0-9]{2}|200))?$/.exec(href);
  if (!match) return null;
  const itemId = internalPageId('#page/' + match[1]); const id = internalPageId('#page/' + match[2]);
  return itemId && id ? { itemId, id, ...(match[3] ? { page: Number(match[3]) } : {}) } : null;
}
function stableHref(itemId: string, id: string) { return '/ui/api/pages/' + encodeURIComponent(itemId) + '/attachments/' + encodeURIComponent(id); }
function downloadHref(itemId: string, id: string, revision: Revision, pageHint?: number) { return stableHref(itemId, id) + '?revision=' + encodeURIComponent(revision) + (pageHint === undefined ? '' : '#page=' + pageHint); }
export function attachmentMarkdown(upload: DraftUpload): string {
  const reference = attachmentReference(upload.href);
  if (!reference || reference.itemId !== upload.attachment.itemId || reference.id !== upload.attachment.id) throw new Error('附件链接与当前页面不一致。');
  const label = upload.attachment.fileName.replace(/[\\\x60*_{}\[\]()<>#+\-.!|]/g, '\\$&');
  return '[' + label + '](' + upload.href + ')';
}
export function referencedUploads(draft: Draft): DraftUpload[] {
  const ids = new Set(markdownLinkDestinations(draft.body).map(attachmentReference).filter(reference => reference?.itemId === draft.itemId).map(reference => reference!.id));
  return (draft.uploads ?? []).filter(upload => upload.attachment.itemId === draft.itemId && ids.has(upload.attachment.id));
}
export function hasVersionedAttachmentLink(body: string): boolean {
  return markdownLinkDestinations(body).some(href => {
    const separator = href.indexOf('?');
    return separator >= 0 && attachmentReference(href.slice(0, separator)) !== null;
  });
}
export function uploadUnavailable(upload: DraftUpload, now = Date.now()): boolean {
  return upload.invalidated === true || !Number.isFinite(Date.parse(upload.expiresAt)) || Date.parse(upload.expiresAt) <= now;
}
export function formatFileBytes(bytes: number): string {
  if (bytes < 1024) return bytes + ' 字节';
  return (bytes / (1024 * (bytes >= 1024 * 1024 ? 1024 : 1))).toFixed(1) + (bytes >= 1024 * 1024 ? ' MiB' : ' KiB') + ' · ' + bytes.toLocaleString('en-US') + ' 字节';
}
function metadata(target: HTMLElement, attachment: Attachment) {
  target.append(node('strong', 'attachment-name', attachment.fileName), node('span', 'attachment-meta', formatFileBytes(attachment.byteLength) + ' · ' + attachment.mediaType), node('code', 'attachment-hash', 'SHA-256：' + attachment.contentHash));
}

interface UploadPanelOptions {
  api: Pick<WikiApi, 'upload'>;
  draft: Draft;
  canChange: () => boolean;
  onUploaded: (upload: DraftUpload) => void;
  onInsert: (upload: DraftUpload) => void;
  onRemove: (uploadId: string) => void;
  messageFor: (error: unknown) => string;
}

export function mountUploadPanel(target: HTMLElement, options: UploadPanelOptions): () => void {
  target.classList.add('attachment-panel');
  const title = node('h2', '', '草稿附件'); title.id = 'draft-attachments-title';
  target.setAttribute('aria-labelledby', title.id);
  const help = node('p', 'field-help', options.draft.itemId
    ? '每个文件最多 32 MiB（33,554,432 字节）。上传只暂存 10 分钟，需插入普通 Markdown 链接并确认发布；离开编辑会取消正在等待的上传。HTML、SVG 和图片不会内嵌执行。'
    : '先发布当前新建页面，再编辑这页上传附件。新建草稿不会提前发布附件。');
  const controls = node('div', 'attachment-controls');
  const label = node('label', 'field-label', '选择本地文件'); label.htmlFor = 'attachment-file';
  const input = node('input', 'attachment-file'); input.id = 'attachment-file'; input.type = 'file';
  const upload = action('上传文件', () => { void startUpload(); });
  const cancel = action('取消上传', () => cancelUpload('已取消上传等待；未插入草稿，也未发布。'), 'button quiet');
  const status = node('p', 'field-help attachment-upload-status'); status.setAttribute('role', 'status'); status.setAttribute('aria-live', 'polite');
  const list = node('div', 'staged-attachments');
  controls.append(label, input, upload, cancel); target.append(title, help, controls, status, list);
  let file: File | null = null;
  let controller: AbortController | null = null;
  let request = 0;
  let disposed = false;
  const current = (token: number) => token === request && !disposed && target.isConnected && options.canChange();
  function fileProblem(selected: File): string | null {
    if (selected.size > MAX_ATTACHMENT_BYTES) return '文件超过 32 MiB（33,554,432 字节）上限。请重新选择较小文件。';
    if (!selected.name.trim() || ['.', '..'].includes(selected.name) || /[\/\\:\u0000-\u001f\u007f-\u009f]/.test(selected.name)) return '文件名不能包含路径分隔符、冒号或控制字符。请重命名后重新选择。';
    return null;
  }
  function render() {
    const enabled = !!options.draft.itemId && options.canChange();
    input.disabled = !enabled;
    upload.disabled = !enabled || !file || !!fileProblem(file) || controller !== null;
    upload.textContent = controller ? '正在上传…' : '上传文件';
    cancel.hidden = controller === null;
    list.replaceChildren();
    if (!options.draft.uploads?.length) list.append(node('p', 'field-help', '当前没有暂存附件。已发布附件不属于这份暂存清单。'));
    for (const staged of options.draft.uploads ?? []) {
      const record = node('div', 'attachment-record staged-attachment'); metadata(record, staged.attachment);
      const expired = uploadUnavailable(staged);
      record.append(node('p', expired ? 'attachment-state error-text' : 'attachment-state', expired
        ? '暂存已失效。草稿正文仍保留；请删除或替换旧链接，并重新上传文件。'
        : '暂存 · 尚未发布 · 有效至 ' + new Date(staged.expiresAt).toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })));
      const actions = node('div', 'action-group');
      const insert = action('插入草稿', () => {
        if (!options.canChange()) return;
        if (uploadUnavailable(staged)) { status.textContent = '暂存已过期，请重新上传；旧链接不会自动替换。'; render(); return; }
        options.onInsert(staged);
      });
      insert.disabled = !enabled || expired || !attachmentReference(staged.href);
      insert.setAttribute('aria-label', '插入附件 ' + staged.attachment.fileName);
      const remove = action('移除暂存记录', () => {
        if (!options.canChange()) return;
        options.onRemove(staged.uploadId); render(); input.focus();
        status.textContent = '已移除暂存记录。正文不会自动改动，请同时删除或替换其中的旧附件链接；没有删除磁盘文件。';
      }, 'text-button');
      remove.disabled = !enabled;
      remove.setAttribute('aria-label', '移除暂存记录 ' + staged.attachment.fileName);
      actions.append(insert, remove); record.append(actions); list.append(record);
    }
    if (options.draft.uploads?.length) list.append(node('p', 'field-help', '暂存只属于当前服务会话。服务重启或重新连接后可能需要重新上传；未插入的暂存附件不会随正文发布。'));
  }
  function cancelUpload(message: string) {
    ++request; controller?.abort(); controller = null; status.textContent = message; render(); input.focus();
  }
  input.addEventListener('change', () => {
    if (controller) cancelUpload('已取消上一个文件的上传等待。新选择的文件尚未上传。');
    file = input.files?.[0] ?? null;
    status.textContent = file ? fileProblem(file) ?? '已选择 ' + file.name + ' · ' + formatFileBytes(file.size) + '，尚未上传。' : '尚未选择文件。';
    render();
  });
  async function startUpload() {
    if (!file || !options.draft.itemId || !options.canChange() || controller) return;
    const problem = fileProblem(file); if (problem) { status.textContent = problem; return; }
    const selected = file; const token = ++request;
    controller = new AbortController(); const signal = controller.signal;
    status.textContent = '正在上传并核验文件字节；尚未发布。'; render();
    try {
      const received = await options.api.upload(options.draft.itemId, selected, signal);
      if (!current(token)) return;
      const staged = snapshotUpload(received, options.draft.itemId);
      const reference = staged ? attachmentReference(staged.href) : null;
      if (!staged || !reference || reference.id !== staged.attachment.id || reference.itemId !== options.draft.itemId) {
        status.textContent = '服务返回的附件标识与当前页面不一致，未加入草稿。'; return;
      }
      if (staged.attachment.byteLength !== selected.size) { status.textContent = '服务返回的附件大小与所选文件不一致，未加入草稿。请重新上传并核对。'; return; }
      options.onUploaded(staged); file = null; input.value = '';
      status.textContent = '文件已暂存，尚未发布。请明确选择“插入草稿”，再查看变更并确认发布。';
    } catch (error) {
      if (!current(token) || signal.aborted) return;
      status.textContent = options.messageFor(error);
    } finally {
      if (token === request && !disposed && target.isConnected) { controller = null; render(); }
    }
  }
  render();
  return () => { disposed = true; ++request; controller?.abort(); controller = null; };
}

/** Bind downloads to the selected immutable revision without changing stored Markdown. */
export function bindAttachmentDownloads(target: HTMLElement, itemId: string | null, revision: Revision | undefined, uploads: DraftUpload[], notify: (message: string) => void) {
  const stagedIds = new Set(uploads.map(upload => upload.attachment.id));
  for (const link of target.querySelectorAll<HTMLAnchorElement>('a[href]')) {
    const href = link.getAttribute('href') ?? ''; const reference = attachmentReference(href);
    if (!reference && !(href.startsWith('/ui/api/pages/') && href.includes('/attachments/'))) continue;
    if (!reference || reference.itemId !== itemId || revision === undefined || stagedIds.has(reference.id)) {
      // A malformed fragment/query must not silently fall through to the current-head GET.
      link.removeAttribute('href'); link.removeAttribute('download');
      link.setAttribute('aria-disabled', 'true');
      link.addEventListener('click', event => { event.preventDefault(); notify('暂存、无效或不属于当前页面版本的附件不能下载。请确认发布后，在对应页面版本的附件列表下载。'); });
    } else {
      link.href = downloadHref(reference.itemId, reference.id, revision, reference.page); link.setAttribute('download', '');
      if (reference.page !== undefined) link.title = '页码提示：第 ' + reference.page + ' 页（由链接提供；下载后是否定位取决于 PDF 阅读器）';
    }
  }
}

export function mountAttachments(target: HTMLElement, options: { api: Pick<WikiApi, 'attachments'>; page: Page; messageFor: (error: unknown) => string }) {
  target.classList.add('attachment-panel', 'published-attachments');
  const heading = node('h2', '', '附件 · 版本 ' + options.page.revision); heading.id = 'published-attachments-title';
  target.setAttribute('aria-labelledby', heading.id);
  const results = node('div', 'attachment-results'); results.setAttribute('aria-live', 'polite');
  target.append(heading, node('p', 'field-help', '这里只列出所选已发布版本的附件；下载仍检查页面当前权限。仅可明确选择在本机查看已验证的小型 PNG、JPEG、WebP 图片；HTML、SVG 和其他文件不会在本页执行。'), results);
  let request = 0;
  async function load() {
    const token = ++request;
    results.setAttribute('aria-busy', 'true'); results.replaceChildren(node('p', 'field-help', '正在读取附件引用…'));
    try {
      const found = await options.api.attachments(options.page.itemId, options.page.revision);
      if (token !== request || !target.isConnected) return;
      if (found.items.some(item => item.itemId !== options.page.itemId || item.href !== downloadHref(item.itemId, item.id, options.page.revision) || !attachmentReference(stableHref(item.itemId, item.id)))) throw new Error('附件下载信息与所选页面版本不一致，未显示下载入口。');
      results.replaceChildren();
      if (!found.items.length) results.append(node('p', 'field-help', '这个已发布版本没有附件。上传暂存不会提前出现在这里。'));
      for (const item of found.items) {
        const record = node('div', 'attachment-record'); metadata(record, item);
        const download = node('a', 'button attachment-download', '下载附件'); download.href = item.href; download.download = item.fileName;
        download.setAttribute('aria-label', '下载附件 ' + item.fileName); record.append(download); results.append(record);
        if (['image/png', 'image/jpeg', 'image/webp'].includes(item.mediaType) && item.byteLength > 0 && item.byteLength <= MAX_BACKGROUND_BYTES) {
          const status = node('p', 'field-help'); status.setAttribute('role', 'status');
          const preview = action('在本机查看图片', () => { void displayImage(); }); preview.setAttribute('aria-label', '在本机查看图片 ' + item.fileName); record.append(preview, status);
          async function displayImage() {
            preview.disabled = true; status.textContent = '正在核对所选修订图片…';
            const controller = new AbortController(); const timer = setTimeout(() => controller.abort(), 10000);
            try {
              const response = await fetch(item.href, { credentials: 'same-origin', cache: 'no-store', signal: controller.signal });
              if (!response.ok) throw new Error('当前权限或服务不允许读取这张图片。');
              if (!record.isConnected) return;
              const reader = response.body?.getReader(); if (!reader) throw new Error('图片响应不可读取。');
              const pieces: Uint8Array[] = []; let length = 0;
              try { while (true) { const part = await reader.read(); if (part.done) break; length += part.value.length; if (length > MAX_BACKGROUND_BYTES || length > item.byteLength) { await reader.cancel(); throw new Error('图片响应超过已确认字节，未显示。'); } pieces.push(part.value); } }
              finally { reader.releaseLock(); }
              const bytes = new Uint8Array(length); let offset = 0; for (const part of pieces) { bytes.set(part, offset); offset += part.length; }
              const hash = [...new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))].map(byte => byte.toString(16).padStart(2, '0')).join('');
              if (length !== item.byteLength || hash !== item.contentHash.toLowerCase().replace(/^sha256:/, '')) throw new Error('图片与当前修订哈希不匹配，未显示。');
              const dataUrl = await loadBackground(new File([bytes], 'local-image', { type: item.mediaType }));
              if (!record.isConnected) return;
              const image = node('img', 'verified-attachment-image'); image.src = dataUrl; image.alt = item.fileName + ' · 版本 ' + options.page.revision;
              const figure = node('figure', 'verified-attachment-figure'); figure.append(image, node('figcaption', 'field-help', item.fileName + ' · 精确修订 ' + options.page.revision + ' · 原文件哈希已核对'));
              record.append(figure); preview.hidden = true; status.textContent = '本机图片预览，不修改正文。';
            } catch (error) { if (record.isConnected) { status.textContent = error instanceof Error ? error.message : '图片验证失败，未显示。'; preview.disabled = false; } }
            finally { clearTimeout(timer); }
          }
        }
      }
    } catch (error) {
      if (token !== request || !target.isConnected) return;
      results.replaceChildren(node('p', 'error-text', error instanceof Error && error.message.includes('页面版本不一致') ? error.message : options.messageFor(error)), action('重新读取附件', () => { void load(); }));
    } finally { if (token === request && target.isConnected) results.setAttribute('aria-busy', 'false'); }
  }
  void load();
}

export function attachmentConfirmation(items: Attachment[]): HTMLElement {
  const section = node('section', 'attachment-confirmation');
  section.append(node('h3', '', '本次确认绑定的附件'), node('p', 'field-help', '以下是服务端按本次正文核验的最终引用集合，与内容哈希一同确认。'));
  if (!items.length) section.append(node('p', 'field-help', '这一版本没有附件引用。未插入正文的暂存文件不会发布。'));
  for (const attachment of items) {
    const record = node('div', 'attachment-record'); metadata(record, attachment); section.append(record);
  }
  return section;
}
