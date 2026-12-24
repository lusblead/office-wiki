import { diffLines } from 'diff';

export function renderDiff(before: string, after: string): HTMLElement {
  const container = document.createElement('div');
  container.className = 'diff-lines';
  const changes = diffLines(before, after);
  if (changes.every(part => !part.added && !part.removed)) {
    const message = document.createElement('p');
    message.className = 'subtle';
    message.textContent = '正文没有变化。';
    container.append(message);
    return container;
  }
  let oldLine = 0;
  let newLine = 0;
  for (const part of changes) {
    const lines = part.value.split('\n');
    if (lines.at(-1) === '') lines.pop();
    for (const line of lines) {
      const row = document.createElement('div');
      row.className = `diff-line ${part.added ? 'added' : part.removed ? 'removed' : 'unchanged'}`;
      const numbers = document.createElement('span');
      numbers.className = 'diff-number';
      const previous = part.added ? '' : String(++oldLine);
      const next = part.removed ? '' : String(++newLine);
      numbers.textContent = `${previous.padStart(3)} ${next.padStart(3)}`;
      numbers.setAttribute('aria-hidden', 'true');
      const sign = document.createElement('span');
      sign.className = 'diff-sign';
      sign.textContent = part.added ? '+' : part.removed ? '−' : ' ';
      const code = document.createElement('code');
      code.textContent = line || ' ';
      row.append(numbers, sign, code);
      container.append(row);
    }
  }
  if ((before.endsWith('\n') !== after.endsWith('\n')) && (before || after)) {
    const notice = document.createElement('p');
    notice.className = 'diff-eof';
    notice.textContent = after.endsWith('\n') ? '新正文以换行结尾。' : '新正文末尾没有换行。';
    container.append(notice);
  }
  return container;
}
