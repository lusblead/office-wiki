import { EditorView, basicSetup } from 'codemirror';
import { markdown } from '@codemirror/lang-markdown';

export function createEditor(host: HTMLElement, body: string, editable: boolean, changed: (body: string) => void) {
  return new EditorView({
    doc: body,
    extensions: [basicSetup, markdown(), EditorView.lineWrapping,
      EditorView.contentAttributes.of({ 'aria-label': 'Markdown 正文', spellcheck: 'false' }),
      EditorView.editable.of(editable),
      EditorView.updateListener.of(update => { if (update.docChanged) changed(update.state.doc.toString()); }),
    ],
    parent: host,
  });
}
