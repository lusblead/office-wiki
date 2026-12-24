export type Revision = string | number;
export interface Page {
  itemId: string;
  key: string;
  title: string;
  body: string;
  revision: Revision;
  headEtag: string;
  contentHash: string;
  updatedAt: string;
  snippet?: string;
}
export interface OverviewEntry {
  itemId: string; title: string; headEtag: string; excerpt: string; updatedAt?: string;
  revisionRef: { kind: string; id: string; revision: Revision; contentHash: string }; tags?: string[];
}
export interface Overview { entries: OverviewEntry[]; total: number; offset: number; nextOffset: number; hasMore: boolean; readCommitSeq: number | string; consistency: string;
}
export interface PageContext { related?: Array<{ itemId: string; title: string; revision: Revision; reason: string }> }
export interface Session {
  csrfToken: string;
  expiresAt: string;
  scope: { namespaceId: string; label: string };
  dataDirectory: string;
  writeEnabled: boolean;
  writeDisabledReason?: string;
}
export interface PageList { items: Page[]; hasMore: boolean; snapshotId?: string; cursor?: string }
export type PageReference = Pick<Page, 'itemId' | 'key' | 'title' | 'revision'>;
export interface BacklinkList { items: PageReference[]; hasMore: boolean }
export const MAX_ATTACHMENT_BYTES = 32 * 1024 * 1024;
export interface Attachment {
  id: string;
  itemId: string;
  fileName: string;
  mediaType: string;
  contentHash: string;
  byteLength: number;
}
export interface DownloadableAttachment extends Attachment { href: string }
export interface AttachmentList { items: DownloadableAttachment[] }
export interface StagedUpload {
  uploadId: string;
  attachment: Attachment;
  href: string;
  expiresAt: string;
}
export const MAX_CONTENT_PAGES = 100;
export const MAX_ZIP_INPUT_BYTES = 52 * 1024 * 1024;
export const MAX_MARKDOWN_IMPORT_JSON_BYTES = 1024 * 1024;
export interface MarkdownImportFile { name: string; body: string }
export interface MarkdownImportInput { commandId: string; skipConflicts: boolean; files: MarkdownImportFile[] }
export interface ImportPage {
  path: string;
  itemId: string;
  title: string;
  body: string;
  sourceItemId?: string | null;
  sourceRevision?: Revision | null;
  attachments: Attachment[];
}
export interface ImportPreview {
  previewId: string;
  commandId: string;
  targetHash: string;
  expiresAt: string;
  namespaceId: string;
  pageCount: number;
  attachmentCount: number;
  totalBytes: number;
  pages: ImportPage[];
  conflicts: Array<{ path: string; title: string; reason: string }>;
  skippedPaths: string[];
  warnings: string[];
  canCommit: boolean;
}
export type ImportConfirmation = Pick<ImportPreview, 'previewId' | 'commandId' | 'targetHash'>;
export interface ImportReceipt { commandId: string; status: 'COMPLETED'; pages: Page[]; skippedCount: number }
export interface PreviewInput {
  commandId: string;
  itemId: string | null;
  expectedHeadEtag: string | null;
  title: string;
  body: string;
  uploadIds?: string[];
}
export interface Preview {
  previewId: string;
  commandId: string;
  itemId: string;
  targetHash: string;
  before: Page | null;
  after: { title: string; body: string; attachments?: Attachment[] };
  expiresAt: string;
}
export interface Receipt { status: 'COMPLETED'; page: Page; commandId: string }
export interface Backup {
  backupId?: string;
  id?: string;
  status?: string;
  createdAt?: string;
  path?: string;
  verifiedAt?: string;
  error?: string;
}
export interface BackupList { items: Backup[]; restoreInstructions: string | string[] }

export class ApiError extends Error {
  constructor(public status: number, message: string, public code?: string) {
    super(message);
    this.name = 'ApiError';
  }
}

/** Browser receives only a scoped session. No bearer secrets or persisted CSRF. */
export class WikiApi {
  private csrfToken = '';
  constructor(private readonly request: typeof fetch = (...args) => fetch(...args)) {}
  useSession(session: Session | null) { this.csrfToken = session?.csrfToken ?? ''; }
  private async call<T>(path: string, body?: unknown, signal?: AbortSignal): Promise<T> {
    const headers: Record<string, string> = { Accept: 'application/json' };
    if (body !== undefined) {
      headers['Content-Type'] = 'application/json';
      if (this.csrfToken) headers['X-CSRF-Token'] = this.csrfToken;
    }
    const response = await this.request(`/ui/api/${path}`, {
      method: body === undefined ? 'GET' : 'POST',
      credentials: 'same-origin', cache: 'no-store', headers,
      body: body === undefined ? undefined : JSON.stringify(body), signal,
    });
    return this.readJson<T>(response);
  }
  private async readJson<T>(response: Response): Promise<T> {
    if (!response.ok) {
      let payload: { message?: string; code?: string; error?: { message?: string; code?: string } } = {};
      try { payload = await response.json(); } catch { /* A proxy may not return JSON. */ }
      throw new ApiError(response.status, payload.message ?? payload.error?.message ?? `请求失败（${response.status}）`, payload.code ?? payload.error?.code);
    }
    if (response.status === 204) return undefined as T;
    return response.json() as Promise<T>;
  }
  session() { return this.call<Session>('session'); }
  exchange(ticket: string) { return this.call<Session>('session/exchange', { ticket }); }
  logout() { return this.call<void>('session/logout', {}); }
  pages(offset = 0, limit = 50) { return this.call<PageList>(`pages?offset=${offset}&limit=${limit}`); }
  page(id: string, revision?: Revision) { return this.call<Page>(`pages/${encodeURIComponent(id)}${revision === undefined ? '' : `?revision=${encodeURIComponent(revision)}`}`); }
  versions(id: string) { return this.call<{ items: Page[] }>(`pages/${encodeURIComponent(id)}/versions`); }
  overview(offset = 0, limit = 50) {
    return this.call<Overview>(`overview?offset=${offset}&limit=${limit}`);
  }
  pageContext(id: string, revision: Revision) { return this.call<PageContext>('pages/' + encodeURIComponent(id) + '/context?revision=' + encodeURIComponent(revision)); }
  search(query: string, offset = 0, limit = 50, snapshotId?: string, cursor?: string) {
    const params = new URLSearchParams({ q: query, offset: String(offset), limit: String(limit), mode: 'lexical' });
    if (snapshotId) params.set('snapshotId', snapshotId);
    if (cursor) params.set('cursor', cursor);
    return this.call<PageList>('search?' + params);
  }
  preview(input: PreviewInput) { return this.call<Preview>('previews', input); }
  commit(preview: Pick<Preview, 'previewId' | 'commandId' | 'targetHash'>) { return this.call<Receipt>('commits', preview); }
  receipt(commandId: string) { return this.call<Receipt>(`receipts/${encodeURIComponent(commandId)}`); }
  backlinks(id: string, offset = 0, limit = 40) { return this.call<BacklinkList>('pages/' + encodeURIComponent(id) + '/backlinks?offset=' + offset + '&limit=' + limit); }
  attachments(id: string, revision: Revision) { return this.call<AttachmentList>('pages/' + encodeURIComponent(id) + '/attachments?revision=' + encodeURIComponent(revision)); }
  async upload(id: string, file: File, signal?: AbortSignal): Promise<StagedUpload> {
    const headers: Record<string, string> = { Accept: 'application/json', 'Content-Type': 'application/octet-stream', 'X-File-Type': file.type || 'application/octet-stream' };
    if (this.csrfToken) headers['X-CSRF-Token'] = this.csrfToken;
    const response = await this.request('/ui/api/pages/' + encodeURIComponent(id) + '/uploads?fileName=' + encodeURIComponent(file.name), {
      method: 'POST', credentials: 'same-origin', cache: 'no-store', headers, body: file, signal,
    });
    return this.readJson<StagedUpload>(response);
  }
  preflightMarkdown(input: MarkdownImportInput, signal?: AbortSignal) { return this.call<ImportPreview>('imports/preflight/markdown', input, signal); }
  async preflightZip(file: File, commandId: string, skipConflicts: boolean, signal?: AbortSignal): Promise<ImportPreview> {
    const headers: Record<string, string> = { Accept: 'application/json', 'Content-Type': 'application/zip' };
    if (this.csrfToken) headers['X-CSRF-Token'] = this.csrfToken;
    const response = await this.request('/ui/api/imports/preflight/zip?commandId=' + encodeURIComponent(commandId) + '&skipConflicts=' + skipConflicts, {
      method: 'POST', credentials: 'same-origin', cache: 'no-store', headers, body: file, signal,
    });
    return this.readJson<ImportPreview>(response);
  }
  cancelImportPreview(previewId: string) { return this.call<void>('imports/previews/' + encodeURIComponent(previewId) + '/cancel', {}); }
  commitImport(confirmation: ImportConfirmation) { return this.call<ImportReceipt>('imports/commits', confirmation); }
  importReceipt(commandId: string) { return this.call<ImportReceipt>('imports/receipts/' + encodeURIComponent(commandId)); }
  async exportPages(pages: Array<Pick<Page, 'itemId' | 'revision'>>, signal?: AbortSignal): Promise<Blob> {
    const headers: Record<string, string> = { Accept: 'application/zip', 'Content-Type': 'application/json' };
    if (this.csrfToken) headers['X-CSRF-Token'] = this.csrfToken;
    const response = await this.request('/ui/api/exports', { method: 'POST', credentials: 'same-origin', cache: 'no-store', headers, body: JSON.stringify({ pages }), signal });
    if (!response.ok) return this.readJson<Blob>(response);
    if (response.headers.get('Content-Type')?.split(';')[0].trim().toLowerCase() !== 'application/zip') throw new ApiError(502, '导出没有返回有效的 ZIP 响应，未开始下载。');
    return response.blob();
  }
  backups() { return this.call<BackupList>('backups'); }
  createBackup() { return this.call<Backup>('backups', {}); }
  async export(page: Page): Promise<Blob> {
    const response = await this.request(`/ui/api/pages/${encodeURIComponent(page.itemId)}/export?revision=${encodeURIComponent(page.revision)}`, {
      credentials: 'same-origin', cache: 'no-store',
    });
    if (!response.ok) throw new ApiError(response.status, `导出失败（${response.status}）`);
    return response.blob();
  }
}
