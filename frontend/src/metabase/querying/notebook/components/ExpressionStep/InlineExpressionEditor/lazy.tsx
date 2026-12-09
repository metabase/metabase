import { Suspense, lazy } from "react";

import type { InlineExpressionEditorProps } from "./InlineExpressionEditor";
import S from "./InlineExpressionEditor.module.css";

// The editor carries CodeMirror and the expression extensions, which no route needs on first paint.
const LazyInlineExpressionEditor = lazy(() =>
  import(
    /* webpackChunkName: "expression-editor" */
    "./InlineExpressionEditor"
  ).then(({ InlineExpressionEditor }) => ({ default: InlineExpressionEditor })),
);

/** An empty frame of the editor's size, so the step doesn't jump when the editor loads. */
function EditorFrame() {
  return (
    <div className={S.frame}>
      <div className={S.row}>
        <div className={S.code} />
      </div>
    </div>
  );
}

export const InlineExpressionEditor = (props: InlineExpressionEditorProps) => (
  <Suspense fallback={<EditorFrame />}>
    <LazyInlineExpressionEditor {...props} />
  </Suspense>
);
