import { Suspense, lazy } from "react";

import { Box } from "metabase/ui";

import { EditorFrame } from "../../../../components/expressions/FormulaDraftEditor/EditorFrame";
import S from "../../../../components/expressions/FormulaDraftEditor/FormulaDraftEditor.module.css";

import type { InlineExpressionEditorProps } from "./InlineExpressionEditor";

// The editor carries CodeMirror and the expression extensions, which no route needs on first paint.
const LazyInlineExpressionEditor = lazy(() =>
  import(
    /* webpackChunkName: "expression-editor" */
    "./InlineExpressionEditor"
  ).then(({ InlineExpressionEditor }) => ({ default: InlineExpressionEditor })),
);

/** An empty frame of the editor's size, so the step doesn't jump when the editor loads. */
function EmptyEditorFrame() {
  return (
    <EditorFrame>
      <Box className={S.code} />
    </EditorFrame>
  );
}

export const InlineExpressionEditor = (props: InlineExpressionEditorProps) => (
  <Suspense fallback={<EmptyEditorFrame />}>
    <LazyInlineExpressionEditor {...props} />
  </Suspense>
);
