import { MAX_ATTACHMENT_BYTES } from './api';
import type { Page, Preview, StagedUpload } from './api';

export interface DraftUpload extends StagedUpload { invalidated?: boolean }

export interface Draft {
  itemId: string | null;
  expectedHeadEtag: string | null;
  baseTitle: string;
  baseBody: string;
  title: string;
  body: string;
  savedAt: string;
  pending?: Pick<Preview, 'previewId' | 'commandId' | 'targetHash'>;
  uploads?: DraftUpload[];
}

/** Keep only non-secret, page-bound metadata. File bytes and transport fields are never stored. */
export function snapshotUpload(value: unknown, itemId: string | null): DraftUpload | null {
  if (!itemId || !value || typeof value !== 'object') return null;
  const upload = value as Partial<DraftUpload>;
  const attachment = upload.attachment;
  if (!attachment || typeof attachment !== 'object' || [upload.uploadId, upload.href, upload.expiresAt, attachment.id, attachment.itemId, attachment.fileName, attachment.mediaType, attachment.contentHash].some(part => typeof part !== 'string')) return null;
  if (!upload.uploadId || attachment.itemId !== itemId || !Number.isSafeInteger(attachment.byteLength) || attachment.byteLength < 0 || attachment.byteLength > MAX_ATTACHMENT_BYTES || !Number.isFinite(Date.parse(upload.expiresAt!))) return null;
  try {
    if (upload.href !== '/ui/api/pages/' + encodeURIComponent(itemId) + '/attachments/' + encodeURIComponent(attachment.id)) return null;
  } catch { return null; }
  return {
    uploadId: upload.uploadId, href: upload.href!, expiresAt: upload.expiresAt!,
    attachment: { id: attachment.id, itemId: attachment.itemId, fileName: attachment.fileName, mediaType: attachment.mediaType, contentHash: attachment.contentHash, byteLength: attachment.byteLength },
    ...(upload.invalidated === true ? { invalidated: true } : {}),
  };
}
function snapshotDraft(draft: Draft): Draft {
  const snapshot: Draft = {
    itemId: draft.itemId, expectedHeadEtag: draft.expectedHeadEtag, baseTitle: draft.baseTitle, baseBody: draft.baseBody,
    title: draft.title, body: draft.body, savedAt: draft.savedAt,
  };
  if (draft.pending) snapshot.pending = { previewId: draft.pending.previewId, commandId: draft.pending.commandId, targetHash: draft.pending.targetHash };
  if (Array.isArray(draft.uploads)) snapshot.uploads = draft.uploads.map(upload => snapshotUpload(upload, draft.itemId)).filter((upload): upload is DraftUpload => upload !== null);
  return snapshot;
}

export function draftFromPage(page: Page | null): Draft {
  return {
    itemId: page?.itemId ?? null, expectedHeadEtag: page?.headEtag ?? null,
    baseTitle: page?.title ?? '', baseBody: page?.body ?? '',
    title: page?.title ?? '', body: page?.body ?? '', savedAt: new Date().toISOString(),
  };
}
export function draftKey(namespace: string, itemId: string | null) {
  return `shared-wiki:draft:v1:${encodeURIComponent(namespace)}:${itemId ?? 'new'}`;
}
export function saveDraft(namespace: string, draft: Draft, storage: Storage = localStorage) {
  storage.setItem(draftKey(namespace, draft.itemId), JSON.stringify({ ...snapshotDraft(draft), savedAt: new Date().toISOString() }));
}
export function readDraft(namespace: string, itemId: string | null, storage: Storage = localStorage): Draft | null {
  try {
    const raw = storage.getItem(draftKey(namespace, itemId));
    if (!raw) return null;
    const draft: unknown = JSON.parse(raw);
    if (!draft || typeof draft !== 'object') return null;
    const value = draft as Partial<Draft>;
    if (value.itemId !== itemId || typeof value.title !== 'string' || typeof value.body !== 'string' || typeof value.baseTitle !== 'string' || typeof value.baseBody !== 'string' || typeof value.savedAt !== 'string') return null;
    if (value.expectedHeadEtag !== null && typeof value.expectedHeadEtag !== 'string') return null;
    if (value.pending && [value.pending.previewId, value.pending.commandId, value.pending.targetHash].some(part => typeof part !== 'string')) return null;
    return snapshotDraft(value as Draft);
  } catch { return null; }
}
export function removeDraft(namespace: string, itemId: string | null, storage: Storage = localStorage) {
  storage.removeItem(draftKey(namespace, itemId));
}
