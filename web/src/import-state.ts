import { MAX_CONTENT_PAGES, MAX_MARKDOWN_IMPORT_JSON_BYTES } from './api';
import type { ImportConfirmation, MarkdownImportInput } from './api';

export class ContentInputError extends Error {
  constructor(message: string) { super(message); this.name = 'ContentInputError'; }
}
function prefix(namespace: string) { return 'shared-wiki:import:v1:' + encodeURIComponent(namespace) + ':'; }
function identity(value: unknown): ImportConfirmation | null {
  if (!value || typeof value !== 'object') return null;
  const item = value as Partial<ImportConfirmation>;
  if ([item.previewId, item.commandId, item.targetHash].some(part => typeof part !== 'string' || !part || part.length > 512 || /[\u0000-\u001f\u007f]/.test(part))) return null;
  return { previewId: item.previewId!, commandId: item.commandId!, targetHash: item.targetHash! };
}
export function pendingImportKey(namespace: string, commandId: string) { return prefix(namespace) + encodeURIComponent(commandId); }
export function readPendingImports(namespace: string, storage: Storage = localStorage): ImportConfirmation[] {
  const results: ImportConfirmation[] = [];
  for (let index = 0; index < storage.length; index++) {
    const key = storage.key(index);
    if (!key?.startsWith(prefix(namespace))) continue;
    let item: ImportConfirmation | null = null;
    try { item = identity(JSON.parse(storage.getItem(key) ?? 'null')); } catch { /* An unknown pending marker must fail closed. */ }
    if (!item || key !== pendingImportKey(namespace, item.commandId)) throw new ContentInputError('本机有无法识别的待核实导入记录。已暂停新导入，请先核对现有记录；不会自动删除或覆盖它。');
    results.push(item);
  }
  return results;
}
export function savePendingImport(namespace: string, confirmation: ImportConfirmation, storage: Storage = localStorage) {
  const clean = identity(confirmation);
  if (!clean) throw new ContentInputError('导入确认身份无效，尚未提交。');
  const key = pendingImportKey(namespace, clean.commandId);
  const serialized = JSON.stringify(clean); const existing = storage.getItem(key);
  if (existing !== null && existing !== serialized) throw new ContentInputError('同一导入命令已有不同的待核实记录，尚未提交。请先核对原命令。');
  storage.setItem(key, serialized);
  if (storage.getItem(key) !== serialized) throw new ContentInputError('浏览器无法可靠保存原导入命令，尚未提交。请检查本机存储后重试。');
}
export function removePendingImport(namespace: string, confirmation: ImportConfirmation, storage: Storage = localStorage) {
  const key = pendingImportKey(namespace, confirmation.commandId); const existing = storage.getItem(key);
  if (existing !== null && existing !== JSON.stringify(identity(confirmation))) throw new ContentInputError('本机待核实记录已变化，已保留记录，请继续按原命令核对。');
  storage.removeItem(key);
}
export async function readMarkdownImportFiles(files: File[], commandId: string, skipConflicts: boolean): Promise<MarkdownImportInput> {
  if (!files.length || files.length > MAX_CONTENT_PAGES) throw new ContentInputError('每批请选择 1 至 100 个 UTF-8 Markdown 文件。');
  if (files.reduce((sum, file) => sum + file.size, 0) > MAX_MARKDOWN_IMPORT_JSON_BYTES) throw new ContentInputError('Markdown 集合超过 1 MiB JSON 入口上限，请改用 ZIP 内容包。');
  const result: MarkdownImportInput = { commandId, skipConflicts, files: [] };
  for (const file of files) {
    let body: string;
    try {
      body = new TextDecoder('utf-8', { fatal: true }).decode(await file.arrayBuffer());
    } catch { throw new ContentInputError('文件“' + file.name + '”无法严格按 UTF-8 读取。请另存为 UTF-8 后重新选择；尚未发送预检。'); }
    if (body.length > 500000) throw new ContentInputError('文件“' + file.name + '”的正文超过 500,000 字符，请拆分为多个页面后重新选择。');
    result.files.push({ name: file.name, body });
  }
  if (new TextEncoder().encode(JSON.stringify(result)).byteLength > MAX_MARKDOWN_IMPORT_JSON_BYTES) throw new ContentInputError('正文、文件名和 JSON 转义后的请求超过 1 MiB，请改用 ZIP 内容包。');
  return result;
}
