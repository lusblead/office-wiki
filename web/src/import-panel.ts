import { ApiError, MAX_CONTENT_PAGES, MAX_ZIP_INPUT_BYTES } from './api';
import type { ImportConfirmation, ImportPreview, ImportReceipt, Session, WikiApi } from './api';
import { attachmentConfirmation, formatFileBytes } from './attachments';
import { ContentInputError, readMarkdownImportFiles, readPendingImports, removePendingImport, savePendingImport } from './import-state';
import { renderMarkdown } from './markdown';
import { bindInternalPageLinks, internalPageHref } from './page-links';

function node<K extends keyof HTMLElementTagNameMap>(tag: K, className = '', text?: string): HTMLElementTagNameMap[K] {
  const element = document.createElement(tag); element.className = className;
  if (text !== undefined) element.textContent = text; return element;
}
function action(label: string, callback: () => void, className = 'button') {
  const button = node('button', className, label); button.type = 'button'; button.addEventListener('click', callback); return button;
}
interface ImportPanelOptions {
  api: Pick<WikiApi, 'preflightMarkdown' | 'preflightZip' | 'cancelImportPreview' | 'commitImport' | 'importReceipt'>;
  session: Session;
  messageFor: (error: unknown) => string;
  setBusy: (busy: boolean) => void;
  onImported: (receipt: ImportReceipt) => void;
  navigate: (id: string) => void;
}

export function mountImportPanel(target: HTMLElement, options: ImportPanelOptions): () => void {
  target.classList.add('data-section', 'portable-import');
  target.append(node('h2', '', '导入 Markdown / ZIP'), node('p', 'field-help', '预检后再确认，只创建新页面，不覆盖同名内容。内容包不包含原权限、作者和完整历史。'));
  const controls = node('div', 'import-controls');
  const modeLabel = node('label', 'field-label', '导入格式'); modeLabel.htmlFor = 'import-format';
  const format = node('select'); format.id = 'import-format';
  for (const [value, label] of [['markdown', 'UTF-8 Markdown 文件集合'], ['zip', 'Markdown / 本产品内容包 ZIP']]) { const option = node('option', '', label); option.value = value; format.append(option); }
  const fileLabel = node('label', 'field-label', '选择本地文件'); fileLabel.htmlFor = 'import-files';
  const input = node('input', 'import-files'); input.id = 'import-files'; input.type = 'file'; input.multiple = true; input.accept = '.md,text/markdown';
  const selected = node('p', 'field-help import-selected', '尚未选择文件。');
  const skipLabel = node('label', 'import-skip'); const skip = node('input'); skip.type = 'checkbox'; skip.id = 'import-skip-conflicts';
  skipLabel.append(skip, node('span', '', '跳过同名页面'));
  const limits = node('details', 'field-help');
  limits.append(node('summary', '', '文件大小与数量限制'), node('p', '', '每批最多 100 页，每页正文最多 500,000 字符且 UTF-8 最多 1 MiB。Markdown 的完整 JSON 请求最多 1 MiB，必须为有效 UTF-8；较大集合请用 ZIP。ZIP 文件最多 52 MiB，实际解压最多 50 MiB、1,000 条目，单附件最多 32 MiB。'));
  const actions = node('div', 'portable-actions');
  const preflight = action('预检所选内容', () => { void runPreflight(); }, 'button primary');
  const cancel = action('取消预检', () => invalidate(false, '已取消预检，现有页面没有改动。'));
  const clear = action('清除文件与预检', () => invalidate(true, '已清除本面板的文件选择和预检，现有页面没有改动。'));
  const recheckStorage = action('重新核对本机导入记录', () => {
    if (state !== 'idle') return;
    readPending();
    if (!storageBlocked) status.textContent = '本机记录已重新核对。请继续核实原命令，或按当前文件明确预检和确认。';
    update();
  }, 'button quiet');
  actions.append(preflight, cancel, clear, recheckStorage); controls.append(modeLabel, format, fileLabel, input, selected, skipLabel, limits, actions);
  const status = node('p', 'field-help portable-status'); status.setAttribute('role', 'status'); status.setAttribute('aria-live', 'polite');
  const releaseNotice = node('p', 'field-help import-release-status'); releaseNotice.hidden = true; releaseNotice.setAttribute('role', 'status');
  const pendingPanel = node('div', 'import-pending'); const previewPanel = node('div', 'import-preview'); const completedPanel = node('div', 'import-completed');
  target.append(controls, status, releaseNotice, pendingPanel, previewPanel, completedPanel);
  const namespace = options.session.scope.namespaceId;
  let files: File[] = []; let commandId = crypto.randomUUID(); let preview: ImportPreview | null = null;
  let pending: ImportConfirmation[] = []; let storageBlocked = false; let disposed = false; let request = 0;
  let state: 'idle' | 'preflight' | 'committing' | 'checking' = 'idle';
  let controller: AbortController | null = null;
  const expired = new Set<string>(); const resettable = new Set<string>();
  const knownPreviews = new Map<string, ImportConfirmation>(); const releaseRequested = new Set<string>(); const attemptedCommands = new Set<string>();
  const alive = () => !disposed && target.isConnected;
  function errorText(error: unknown) {
    if (error instanceof ContentInputError) return error.message;
    if (error instanceof ApiError) {
      if (error.status === 409) return '目标页面发生同名或内容冲突，本次没有发布新页面。请重新预检；可明确选择跳过冲突。';
      if (error.status === 422) return '内容解析或边界校验被拒绝，本次没有发布新页面：' + error.message;
      if (error.status === 413) return '输入超过服务边界。Markdown JSON 最多 1 MiB；ZIP 原文件最多 52 MiB，实际内容最多 50 MiB。';
      if (error.status === 429) return '临时预检容量已满，文件选择已保留。请稍后明确重试预检；不会自动重试、提交或另建命令。';
    }
    return options.messageFor(error);
  }
  function readPending() {
    try { pending = readPendingImports(namespace); storageBlocked = false; }
    catch (error) { storageBlocked = true; status.textContent = error instanceof ContentInputError ? error.message : '浏览器无法读取本机待核实导入记录。已暂停新导入，不会忽略旧命令继续写入。'; }
  }
  function rememberPreview(found: ImportPreview, expectedCommand: string): ImportConfirmation | null {
    if (found?.namespaceId !== namespace || found.commandId !== expectedCommand || [found.previewId, found.commandId, found.targetHash].some(value => typeof value !== 'string' || !value || value.length > 512)) return null;
    const record = { previewId: found.previewId, commandId: found.commandId, targetHash: found.targetHash };
    knownPreviews.set(record.previewId, record); return record;
  }
  function releasePreview(record: ImportConfirmation) {
    if (attemptedCommands.has(record.commandId) || releaseRequested.has(record.previewId)) return;
    let stored: ImportConfirmation[];
    try { stored = readPendingImports(namespace); } catch { return; }
    if ([...pending, ...stored].some(item => item.previewId === record.previewId || item.commandId === record.commandId)) return;
    releaseRequested.add(record.previewId); knownPreviews.delete(record.previewId);
    void options.api.cancelImportPreview(record.previewId).catch(() => {
      if (!alive()) return;
      releaseNotice.textContent = '临时预检释放尚未确认，将按十分钟有效期失效。没有自动重试，也未改动文件或已发布内容；如容量仍满，请稍后明确重试预检。';
      releaseNotice.hidden = false;
    });
  }
  function releaseUnusedPreviews() { for (const record of knownPreviews.values()) releasePreview(record); }
  function update() {
    const locked = !options.session.writeEnabled || storageBlocked || pending.length > 0 || state === 'committing' || state === 'checking';
    input.disabled = locked; format.disabled = locked; skip.disabled = locked;
    preflight.disabled = locked || !files.length || state === 'preflight';
    preflight.textContent = state === 'preflight' ? '正在预检…' : '预检所选内容';
    cancel.hidden = state !== 'preflight' && !preview; cancel.disabled = locked; clear.hidden = !files.length && !preview; clear.disabled = locked;
    recheckStorage.hidden = !storageBlocked; recheckStorage.disabled = state !== 'idle';
    selected.textContent = files.length ? '已选择 ' + files.length + ' 个文件：' + files.map(file => file.name).join('、') : '';
    for (const button of previewPanel.querySelectorAll<HTMLButtonElement>('button.import-confirm')) button.disabled = locked || state !== 'idle' || !preview?.canCommit || preview.pageCount < 1 || preview.pageCount > MAX_CONTENT_PAGES || Date.parse(preview.expiresAt) <= Date.now();
    renderPending();
  }
  function invalidate(clearFiles: boolean, message: string) {
    if (pending.length || state === 'committing' || state === 'checking') return;
    ++request; controller?.abort(); controller = null; state = 'idle'; preview = null; commandId = crypto.randomUUID();
    releaseUnusedPreviews();
    if (clearFiles) { files = []; input.value = ''; }
    previewPanel.replaceChildren(); status.textContent = message; update();
  }
  format.addEventListener('change', () => {
    invalidate(true, '导入格式已变更，请重新选择文件并预检。');
    input.multiple = format.value === 'markdown'; input.accept = format.value === 'markdown' ? '.md,text/markdown' : '.zip,application/zip';
  });
  input.addEventListener('change', () => {
    invalidate(false, '文件选择已变更，尚未预检或导入。'); files = [...(input.files ?? [])]; update();
  });
  skip.addEventListener('change', () => invalidate(false, '跳过策略已变更，需按新的命令重新预检；没有覆盖任何页面。'));
  async function runPreflight() {
    if (!files.length || !options.session.writeEnabled || pending.length || storageBlocked || state !== 'idle') return;
    const token = ++request; const selectedFiles = [...files]; const currentCommand = commandId; const skipConflicts = skip.checked;
    controller = new AbortController(); const signal = controller.signal;
    state = 'preflight'; preview = null; previewPanel.replaceChildren(); status.textContent = '正在预检落点、边界、冲突与映射；还没有发布任何页面。'; update();
    try {
      let found: ImportPreview;
      if (format.value === 'zip') {
        if (selectedFiles.length !== 1 || selectedFiles[0].size > MAX_ZIP_INPUT_BYTES) throw new ContentInputError('请选择一个不超过 52 MiB 的 ZIP；实际解压内容仍最多 50 MiB。');
        found = await options.api.preflightZip(selectedFiles[0], currentCommand, skipConflicts, signal);
      } else {
        const payload = await readMarkdownImportFiles(selectedFiles, currentCommand, skipConflicts);
        if (token !== request || signal.aborted || !alive()) return;
        found = await options.api.preflightMarkdown(payload, signal);
      }
      const exact = rememberPreview(found, currentCommand);
      if (token !== request || signal.aborted || !alive()) { if (exact) releasePreview(exact); return; }
      if (!exact || !Number.isFinite(Date.parse(found.expiresAt)) || !Array.isArray(found.pages) || !Array.isArray(found.conflicts) || !Array.isArray(found.warnings) || !Array.isArray(found.skippedPaths)) {
        if (exact) releasePreview(exact);
        throw new ContentInputError('预检身份或落点与当前选择不一致，未开放确认。请重新预检。');
      }
      preview = found; renderPreview();
      status.textContent = found.canCommit && found.pageCount > 0 ? '预检已返回。请逐项核对落点、冲突、损失和正文，再明确确认导入。' : '预检尚不能确认。请查看冲突和提示，调整文件或明确跳过策略后重新预检。';
    } catch (error) { if (token === request && !signal.aborted && alive()) status.textContent = errorText(error); }
    finally { if (token === request && alive()) { controller = null; state = 'idle'; update(); } }
  }
  function renderPreview() {
    previewPanel.replaceChildren(); if (!preview) return;
    const batch = preview;
    previewPanel.append(node('h3', '', '本批预检结果'), node('p', 'import-target', '落点：' + options.session.scope.label + ' · ' + batch.namespaceId + '；只创建新页面'));
    const stats = node('div', 'import-stats');
    for (const [name, value] of [['页面', batch.pageCount], ['附件', batch.attachmentCount], ['跳过', batch.skippedPaths.length]]) stats.append(node('span', '', name + '：' + value));
    stats.append(node('span', '', '实际内容：' + formatFileBytes(batch.totalBytes))); previewPanel.append(stats);
    const review = node('div', 'import-review-notes');
    const conflictHeading = node('h4', '', '冲突与跳过'); review.append(conflictHeading);
    if (!batch.conflicts.length) review.append(node('p', 'field-help', '本次预检未返回同名目标冲突。'));
    const conflicts = node('ul');
    for (const conflict of batch.conflicts) conflicts.append(node('li', '', conflict.path + ' · ' + conflict.title + '：' + conflict.reason));
    for (const path of batch.skippedPaths) conflicts.append(node('li', '', '明确跳过：' + path));
    review.append(conflicts, node('h4', '', '损失与提示'));
    const warnings = node('ul');
    for (const warning of batch.warnings) warnings.append(node('li', '', warning));
    if (!batch.warnings.length) warnings.append(node('li', '', '服务未报告额外损失。内容包仍不保留全部 ACL、作者身份和完整历史。'));
    review.append(warnings); previewPanel.append(review);
    const pageReview = node('div', 'import-page-review'); const choices = node('div', 'import-page-choices'); choices.setAttribute('aria-label', '选择要预览的导入页面');
    const detail = node('section', 'import-page-detail');
    function showPage(index: number) {
      const item = batch.pages[index]; if (!item) return;
      for (const [buttonIndex, button] of [...choices.querySelectorAll('button')].entries()) { button.classList.toggle('selected', buttonIndex === index); button.setAttribute('aria-pressed', String(buttonIndex === index)); }
      detail.replaceChildren(node('h4', '', item.title), node('p', 'field-help', '来源路径：' + item.path), node('code', 'data-path', '新本地 ID：' + item.itemId));
      if (item.sourceItemId) detail.append(node('p', 'field-help', '来源 ID：' + item.sourceItemId + (item.sourceRevision === null || item.sourceRevision === undefined ? '' : ' · 来源版本 ' + item.sourceRevision)));
      detail.append(node('p', 'field-help', '正文预览：这里只阅读内容，链接不会执行；新页面和附件尚未发布。'));
      const body = node('div', 'markdown-body import-body-preview'); body.append(renderMarkdown(item.body));
      for (const link of body.querySelectorAll('a')) { link.removeAttribute('href'); link.removeAttribute('target'); link.setAttribute('aria-disabled', 'true'); }
      detail.append(body);
      if (item.attachments?.length) detail.append(attachmentConfirmation(item.attachments));
    }
    batch.pages.forEach((item, index) => {
      const button = action('', () => showPage(index), 'import-page-choice');
      button.append(node('strong', '', item.title || '未命名页面'), node('span', 'page-reference-meta', item.path)); choices.append(button);
    });
    if (batch.pages.length) { pageReview.append(choices, detail); previewPanel.append(pageReview); showPage(0); }
    const identity = node('details', 'preview-identity'); identity.append(node('summary', '', '查看导入绑定信息'), node('p', '', '命令：' + batch.commandId), node('p', '', '批次哈希：' + batch.targetHash), node('p', '', '确认有效至：' + new Date(batch.expiresAt).toLocaleString('zh-CN')));
    const confirmation = action('确认导入本批内容', () => { void confirmPreview(); }, 'button primary import-confirm');
    previewPanel.append(identity, node('p', 'field-help', '确认只提交这一份预检绑定的内容和新本地身份；不覆盖旧页面。'), confirmation);
  }
  function renderPending() {
    pendingPanel.replaceChildren();
    if (!pending.length) return;
    pendingPanel.append(node('h3', '', '导入结果待核实'), node('p', 'field-help', '本机保留 ' + pending.length + ' 条原命令。核实前不会创建另一条导入命令；404 仅表示当前没有完成收据，不等于可以盲目重建。'));
    const record = pending[0]; pendingPanel.append(node('code', 'data-path', record.commandId));
    const controls = node('div', 'portable-actions');
    const check = action('再次核对原命令收据', () => { void checkReceipt(record); });
    const retry = action('按原命令重试确认', () => { void runCommit(record); }, 'button quiet');
    check.disabled = state !== 'idle'; retry.disabled = state !== 'idle' || !options.session.writeEnabled;
    controls.append(check, retry);
    if (resettable.has(record.commandId)) {
      pendingPanel.append(node('p', 'field-help', '该预检已经过期，原命令当前没有持久完成收据。可继续核对；若明确决定重新预检，请解除下面这条本机标记。此操作不会删除任何已发布页面。'));
      const reset = action('解除此待核实标记，返回预检', () => {
        if (state !== 'idle' || !resettable.has(record.commandId)) return;
        try {
          removePendingImport(namespace, record); readPending(); preview = null; previewPanel.replaceChildren(); commandId = crypto.randomUUID();
          status.textContent = '已按你的选择解除这条本机待核实标记。请核对已有页面，再明确重新预检；没有自动导入。'; update();
        } catch (error) { storageBlocked = true; status.textContent = errorText(error); update(); }
      });
      reset.disabled = state !== 'idle'; controls.append(reset);
    }
    pendingPanel.append(controls);
  }
  async function confirmPreview() {
    if (!preview || !preview.canCommit || preview.pageCount < 1 || preview.pageCount > MAX_CONTENT_PAGES || state !== 'idle' || !options.session.writeEnabled || pending.length || storageBlocked) return;
    if (Date.parse(preview.expiresAt) <= Date.now()) { status.textContent = '预检已经过期，尚未提交。请重新预检并核对内容。'; update(); return; }
    readPending(); if (pending.length || storageBlocked) { update(); return; }
    const exact: ImportConfirmation = { previewId: preview.previewId, commandId: preview.commandId, targetHash: preview.targetHash };
    try { savePendingImport(namespace, exact); readPending(); }
    catch (error) { storageBlocked = true; status.textContent = error instanceof ContentInputError ? error.message : '浏览器无法保存原导入命令，尚未提交。请检查本机存储后重试。'; update(); return; }
    await runCommit(exact);
  }
  function finishReceipt(record: ImportConfirmation, receipt: ImportReceipt) {
    if (receipt.commandId !== record.commandId || receipt.status !== 'COMPLETED' || !Array.isArray(receipt.pages)) throw new ContentInputError('收据身份与原导入命令不一致，仍保留原命令待核实。');
    attemptedCommands.delete(record.commandId);
    for (const [id, known] of knownPreviews) if (known.commandId === record.commandId) knownPreviews.delete(id);
    let cleanupFailed = false;
    try { removePendingImport(namespace, record); } catch { cleanupFailed = true; }
    readPending(); expired.delete(record.commandId); resettable.delete(record.commandId);
    if (!alive()) return;
    preview = null; previewPanel.replaceChildren(); completedPanel.replaceChildren(node('h3', '', '导入已完成'), node('p', '', '持久收据已确认：新建 ' + receipt.pages.length + ' 页，跳过 ' + receipt.skippedCount + ' 项。'));
    const resultPages = node('div', 'import-result-pages');
    for (const item of receipt.pages) {
      const link = node('a', 'backlink-link'); const href = internalPageHref(item.itemId);
      if (href) link.href = href;
      link.append(node('strong', '', item.title), node('span', 'page-reference-meta', '版本 ' + item.revision + ' · ' + item.key), node('span', 'page-reference-id', item.itemId)); resultPages.append(link);
    }
    bindInternalPageLinks(resultPages, options.navigate); completedPanel.append(resultPages);
    status.textContent = cleanupFailed ? '服务已确认导入完成，但本机标记清理失败。重开后仍可按原命令再次核对，不会自动重复导入。' : '导入已由原命令的持久收据确认。可打开新页面继续阅读。';
    files = []; input.value = ''; commandId = crypto.randomUUID();
    try { options.onImported(receipt); } catch { status.textContent += ' 页面列表尚未刷新，可手动重新读取；持久收据仍然有效。'; }
  }
  async function checkReceipt(record: ImportConfirmation) {
    if (state === 'checking') return;
    state = 'checking'; status.textContent = '正在核对原导入命令的持久收据，不会另建命令。'; update();
    try { finishReceipt(record, await options.api.importReceipt(record.commandId)); }
    catch (error) {
      if (!alive()) return;
      if (error instanceof ApiError && error.status === 404) {
        if (expired.has(record.commandId)) resettable.add(record.commandId);
        status.textContent = expired.has(record.commandId) ? '预检已过期，原命令当前没有持久完成收据。请继续核对，或明确解除本机标记后重新预检。' : '原命令暂时没有完成收据，结果仍待核实。可以再次查询或按原命令重试确认，不会自动创建新批次。';
      } else { resettable.delete(record.commandId); status.textContent = errorText(error); }
    } finally { if (alive()) { state = 'idle'; update(); } }
  }
  async function runCommit(record: ImportConfirmation) {
    if (state !== 'idle' || !options.session.writeEnabled || storageBlocked) return;
    attemptedCommands.add(record.commandId);
    state = 'committing'; options.setBusy(true); status.textContent = '正在确认本批内容。原命令已保存在本机，请等待持久收据。'; update();
    try { finishReceipt(record, await options.api.commitImport(record)); }
    catch (error) {
      if (error instanceof ApiError && [409, 422].includes(error.status)) {
        try { removePendingImport(namespace, record); readPending(); }
        catch { storageBlocked = true; }
        attemptedCommands.delete(record.commandId); releasePreview(record);
        if (alive()) { preview = null; previewPanel.replaceChildren(); status.textContent = errorText(error); }
      } else {
        if (error instanceof ApiError && error.status === 410) expired.add(record.commandId);
        if (alive()) await checkReceipt(record);
      }
    } finally { options.setBusy(false); if (alive()) { state = 'idle'; update(); } }
  }
  readPending(); update();
  if (!options.session.writeEnabled) status.textContent = '当前为只读模式，导入入口未开放。已发布内容仍可阅读和导出。';
  if (pending.length && !storageBlocked) void checkReceipt(pending[0]);
  return () => { disposed = true; ++request; controller?.abort(); releaseUnusedPreviews(); };
}
