/** Browser-only, bounded non-secret preferences. No network or knowledge writes. */
export const READING_KEY = 'shared-wiki:reading:v1';
export const MAX_BACKGROUND_BYTES = 2 * 1024 * 1024;
export interface ReadingPreferences {
  version: 1; scale: number; width: number; theme: 'light' | 'dark';
  background: 'default' | 'color' | 'image'; color: string; image: string; opacity: number; blur: number;
}
export const DEFAULT_READING: Readonly<ReadingPreferences> = Object.freeze({ version: 1, scale: 100, width: 78, theme: 'light', background: 'default', color: '#e8edf3', image: '', opacity: 35, blur: 0 });
const numberIn = (value: unknown, low: number, high: number) => typeof value === 'number' && Number.isFinite(value) && value >= low && value <= high;

export function imageMediaType(bytes: Uint8Array): string | null {
  if (bytes.length >= 24 && [137, 80, 78, 71, 13, 10, 26, 10].every((value, index) => bytes[index] === value)) return 'image/png';
  if (bytes.length >= 4 && bytes[0] === 255 && bytes[1] === 216 && bytes[2] === 255) return 'image/jpeg';
  if (bytes.length >= 16 && String.fromCharCode(...bytes.slice(0, 4)) === 'RIFF' && String.fromCharCode(...bytes.slice(8, 12)) === 'WEBP') {
    const size = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength).getUint32(4, true);
    if (size + 8 === bytes.length) return 'image/webp';
  }
  return null;
}
function safeImage(value: unknown): value is string {
  if (typeof value !== 'string' || value.length > MAX_BACKGROUND_BYTES * 4 / 3 + 128) return false;
  const match = /^data:(image\/(?:png|jpeg|webp));base64,([A-Za-z0-9+/]+={0,2})$/.exec(value);
  if (!match) return false;
  try { const raw = atob(match[2]); return raw.length <= MAX_BACKGROUND_BYTES && imageMediaType(Uint8Array.from(raw, c => c.charCodeAt(0))) === match[1]; }
  catch { return false; }
}
export function validatePreferences(value: unknown): ReadingPreferences {
  if (!value || typeof value !== 'object') return { ...DEFAULT_READING };
  const data = value as Partial<ReadingPreferences>;
  return {
    version: 1, scale: numberIn(data.scale, 80, 200) ? data.scale! : 100,
    width: numberIn(data.width, 50, 100) ? data.width! : 78,
    theme: data.theme === 'dark' ? 'dark' : 'light',
    background: data.background === 'color' ? 'color' : data.background === 'image' && safeImage(data.image) ? 'image' : 'default',
    color: typeof data.color === 'string' && /^#[0-9a-f]{6}$/i.test(data.color) ? data.color : DEFAULT_READING.color,
    image: safeImage(data.image) ? data.image : '',
    opacity: numberIn(data.opacity, 0, 100) ? data.opacity! : 35,
    blur: numberIn(data.blur, 0, 12) ? data.blur! : 0,
  };
}
export function readPreferences(storage: Storage = localStorage): ReadingPreferences {
  try { return validatePreferences(JSON.parse(storage.getItem(READING_KEY) || 'null')); } catch { return { ...DEFAULT_READING }; }
}
export function savePreferences(value: ReadingPreferences, storage: Storage = localStorage) {
  storage.setItem(READING_KEY, JSON.stringify(validatePreferences(value)));
}
export function resetPreferences(storage: Storage = localStorage) { storage.removeItem(READING_KEY); return { ...DEFAULT_READING }; }
export function applyPreferences(value: ReadingPreferences, target = document.documentElement) {
  const settings = validatePreferences(value);
  target.dataset.readingTheme = settings.theme;
  target.dataset.readingBackground = settings.background;
  target.style.setProperty('--reading-scale', String(settings.scale / 100));
  target.style.setProperty('--reading-width', settings.width + 'ch');
  target.style.setProperty('--reading-background-color', settings.color);
  // Whitelisted data URL cannot contain CSS delimiters, external links, or an executable format.
  target.style.setProperty('--reading-background-image', settings.image ? `url("${settings.image}")` : 'none');
  target.style.setProperty('--reading-background-opacity', String(settings.opacity / 100));
  target.style.setProperty('--reading-background-blur', settings.blur + 'px');
}
export function decodeBackground(dataUrl: string): Promise<{ width: number; height: number }> {
  return new Promise((resolve, reject) => {
    const image = new Image(); const timer = setTimeout(() => finish(new Error('背景图片解码超时，请选择较小的图片。')), 5000);
    function finish(error?: Error) {
      clearTimeout(timer); image.onload = null; image.onerror = null;
      if (error) { image.src = ''; reject(error); }
      else resolve({ width: image.naturalWidth, height: image.naturalHeight });
    }
    image.onload = () => finish(); image.onerror = () => finish(new Error('图片内容无法解码，未更换背景。'));
    image.src = dataUrl;
  });
}
export async function loadBackground(file: File, decode = decodeBackground): Promise<string> {
  if (!file.size || file.size > MAX_BACKGROUND_BYTES) throw new Error('背景图片最多 2 MiB，请选择较小的 PNG、JPEG 或 WebP。');
  const bytes = new Uint8Array(await file.arrayBuffer());
  if (bytes.length !== file.size || bytes.length > MAX_BACKGROUND_BYTES) throw new Error('背景图片字节不一致，未更换背景。');
  const mediaType = imageMediaType(bytes);
  if (!mediaType) throw new Error('只接受实际 PNG、JPEG 或 WebP 图片；HTML、SVG 和外链不能作为背景。');
  let binary = ''; for (const byte of bytes) binary += String.fromCharCode(byte);
  const data = `data:${mediaType};base64,${btoa(binary)}`;
  const dimensions = await decode(data);
  if (!dimensions.width || !dimensions.height || dimensions.width > 8192 || dimensions.height > 8192 || dimensions.width * dimensions.height > 24_000_000) throw new Error('背景图片像素过大，最长边限 8192，合计限 2400 万像素。');
  return data;
}

function node<K extends keyof HTMLElementTagNameMap>(tag: K, text = '') { const item = document.createElement(tag); item.textContent = text; return item; }
export function showReadingSettings(notify: (message: string) => void): HTMLDialogElement {
  const existing = document.querySelector<HTMLDialogElement>('#reading-settings'); if (existing) { existing.focus(); return existing; }
  const returnFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  const dialog = node('dialog'); dialog.id = 'reading-settings'; dialog.className = 'preview-dialog reading-settings';
  dialog.setAttribute('aria-labelledby', 'reading-settings-title'); dialog.setAttribute('aria-describedby', 'reading-settings-help');
  const title = node('h2', '阅读设置'); title.id = 'reading-settings-title';
  const help = node('p', '仅保存到此浏览器当前地址；不上传图片、不修改正文。正文始终保留不透明底色。服务换端口后浏览器可能使用独立偏好。'); help.id = 'reading-settings-help'; help.className = 'field-help';
  const fields = node('div'); fields.className = 'reading-settings-fields';
  const feedback = node('p'); feedback.setAttribute('role', 'status'); feedback.className = 'reading-setting-status';
  let value = readPreferences(); let imageRequest = 0;
  const controls = new Map<keyof ReadingPreferences, HTMLInputElement | HTMLSelectElement>();
  function update(next: ReadingPreferences) {
    try { savePreferences(next); value = validatePreferences(next); applyPreferences(value); feedback.textContent = '已保存到本机。'; }
    catch { feedback.textContent = '浏览器无法保存设置，当前偏好未更改。可移除背景图片后重试。'; }
  }
  function row(label: string, control: HTMLInputElement | HTMLSelectElement) {
    const wrapper = node('label', label); wrapper.htmlFor = control.id; wrapper.append(control); fields.append(wrapper);
  }
  function range(key: 'scale' | 'width' | 'opacity' | 'blur', label: string, min: number, max: number, unit: string) {
    const input = node('input'); input.type = 'range'; input.id = 'reading-' + key; input.min = String(min); input.max = String(max); input.step = key === 'scale' ? '10' : '1'; input.value = String(value[key]); controls.set(key, input);
    const output = node('output', value[key] + unit); output.htmlFor = input.id; input.setAttribute('aria-valuetext', output.value);
    input.addEventListener('input', () => { update({ ...value, [key]: Number(input.value) }); output.value = value[key] + unit; input.setAttribute('aria-valuetext', output.value); });
    row(label, input); input.parentElement!.append(output);
  }
  function select(key: 'theme' | 'background', label: string, choices: string[][]) {
    const input = node('select'); input.id = 'reading-' + key;
    for (const [id, label] of choices) { const option = node('option', label); option.value = id; input.append(option); }
    input.value = value[key]; controls.set(key, input);
    input.addEventListener('change', () => { ++imageRequest; if (key === 'background' && input.value === 'image' && !value.image) { feedback.textContent = '请先选择本地图片。'; input.value = value.background; return; } update({ ...value, [key]: input.value }); }); row(label, input);
  }
  range('scale', '全局字号（含导航和按钮）', 80, 200, '%');
  range('width', '正文行宽', 50, 100, ' 字符');
  select('theme', '明暗主题', [['light', '明亮'], ['dark', '深色']]);
  select('background', '背景方式', [['default', '安全默认'], ['color', '纯色'], ['image', '本地图片']]);
  const color = node('input'); color.type = 'color'; color.id = 'reading-color'; color.value = value.color; controls.set('color', color); row('背景颜色', color);
  color.addEventListener('input', () => { ++imageRequest; update({ ...value, background: 'color', color: color.value }); controls.get('background')!.value = value.background; });
  const file = node('input'); file.type = 'file'; file.id = 'reading-image'; file.accept = 'image/png,image/jpeg,image/webp'; row('本地背景图片（不超过 2 MiB）', file);
  file.addEventListener('change', async () => {
    const selected = file.files?.[0]; const request = ++imageRequest; if (!selected) return;
    feedback.textContent = '正在本机检查图片…';
    try { const image = await loadBackground(selected); if (request !== imageRequest || !dialog.isConnected || !dialog.open) return; update({ ...value, image, background: 'image' }); controls.get('background')!.value = value.background; }
    catch (error) { if (request === imageRequest && dialog.isConnected) feedback.textContent = error instanceof Error ? error.message : '图片检查失败，原设置保留。'; }
    finally { if (request === imageRequest) file.value = ''; }
  });
  range('opacity', '背景图片可见度', 0, 100, '%'); range('blur', '背景柔化', 0, 12, ' px');
  const footer = node('div'); footer.className = 'dialog-footer';
  const reset = node('button', '恢复默认'); reset.type = 'button'; reset.className = 'button'; reset.id = 'reading-reset';
  reset.onclick = () => { ++imageRequest; try { value = resetPreferences(); applyPreferences(value); dialog.close(); notify('阅读设置已恢复默认；正文、草稿与其他本机数据未改动。'); } catch { feedback.textContent = '无法清除本机设置，请检查浏览器存储权限。'; } };
  const close = node('button', '完成'); close.type = 'button'; close.className = 'button primary'; close.onclick = () => dialog.close(); footer.append(reset, close);
  dialog.append(title, help, fields, feedback, footer);
  dialog.addEventListener('cancel', event => { event.preventDefault(); dialog.close(); });
  dialog.addEventListener('close', () => { ++imageRequest; dialog.remove(); if (returnFocus?.isConnected) returnFocus.focus(); }, { once: true });
  document.body.append(dialog); dialog.showModal(); controls.get('scale')!.focus(); return dialog;
}
