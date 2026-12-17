// The JSON editor of the page: CodeMirror 6, bundled into one file by build.mjs and loaded as the
// global FhirEditor. Colors come from CSS variables and classes (see app.css), so the editor
// follows the light and the dark theme of the page.
import { basicSetup } from "codemirror";
import { EditorView, keymap } from "@codemirror/view";
import { EditorState, Prec } from "@codemirror/state";
import { json, jsonParseLinter } from "@codemirror/lang-json";
import { syntaxHighlighting } from "@codemirror/language";
import { linter, lintGutter, setDiagnostics } from "@codemirror/lint";
import { classHighlighter } from "@lezer/highlight";

/**
 * @param parent   the element the editor is put into
 * @param options  doc: the initial text; onSubmit: called on Ctrl-Enter / Cmd-Enter;
 *                 onChange: called when the text changes
 */
export function create(parent, options = {}) {
  const submit = Prec.highest(
    keymap.of([
      {
        key: "Mod-Enter",
        run: () => {
          if (options.onSubmit) options.onSubmit();
          return true;
        },
      },
    ]),
  );
  const view = new EditorView({
    parent,
    state: EditorState.create({
      doc: options.doc || "",
      extensions: [
        submit,
        basicSetup,
        json(),
        syntaxHighlighting(classHighlighter),
        lintGutter(),
        // Syntax errors of the JSON itself, while typing. An empty editor is not an error.
        linter((v) => (v.state.doc.length === 0 ? [] : jsonParseLinter()(v)), { delay: 400 }),
        EditorView.updateListener.of((update) => {
          if (update.docChanged && options.onChange) options.onChange();
        }),
      ],
    }),
  });

  /** Offset of a 1-based line and column, clamped to the document. */
  const offsetOf = (line, col) => {
    const doc = view.state.doc;
    const l = doc.line(Math.min(Math.max(line || 1, 1), doc.lines));
    return Math.min(l.from + Math.max((col || 1) - 1, 0), l.to);
  };

  /**
   * The range to mark for a position reported by the validator. The validator reports the end of
   * an element (after the closing quote of a string, after the opening brace of an object), so
   * the token in front of the position is marked: the whole string, the number, or the bracket.
   */
  const tokenAt = (pos) => {
    const doc = view.state.doc;
    const line = doc.lineAt(pos);
    const before = doc.sliceString(line.from, pos);
    let start = before.length;
    if (before.endsWith('"')) {
      // Back to the opening quote of this string (a quote that is not escaped).
      start = before.length - 1;
      do {
        start = before.lastIndexOf('"', start - 1);
      } while (start > 0 && before[start - 1] === "\\");
      if (start < 0) start = before.length - 1;
    } else if (/[^\s,:{}\[\]]$/.test(before)) {
      start = before.search(/[^\s,:{}\[\]]+$/);
    } else if (before.length > 0) {
      start = before.length - 1;
    }
    const from = line.from + start;
    return from < pos ? [from, pos] : [pos, Math.min(pos + 1, doc.length)];
  };

  return {
    view,
    getValue: () => view.state.doc.toString(),
    setValue: (text) =>
      view.dispatch({ changes: { from: 0, to: view.state.doc.length, insert: text }, selection: { anchor: 0 } }),
    focus: () => view.focus(),
    /** Puts the cursor on a 1-based line and column and scrolls it into view. */
    goTo: (line, col) => {
      const pos = offsetOf(line, col);
      view.dispatch({ selection: { anchor: pos }, effects: EditorView.scrollIntoView(pos, { y: "center" }) });
      view.focus();
    },
    /**
     * Shows issues in the text and in the gutter.
     * @param issues [{line, col, severity: "error" | "warning" | "info", message}]
     */
    setIssues: (issues) => {
      const doc = view.state.doc;
      const diagnostics = issues
        .filter((issue) => issue.line >= 1 && issue.line <= doc.lines)
        .map((issue) => {
          const [from, to] = tokenAt(offsetOf(issue.line, issue.col));
          return { from, to, severity: issue.severity, message: issue.message };
        })
        .sort((a, b) => a.from - b.from);
      view.dispatch(setDiagnostics(view.state, diagnostics));
    },
  };
}
