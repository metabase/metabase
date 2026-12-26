import { Suspense, lazy } from "react";

import { EmptyEditorFrame } from "metabase/querying/components/expressions/FormulaDraftEditor/EmptyEditorFrame";

import type { InlineExpressionEditorProps } from "./InlineExpressionEditor";

// The editor carries CodeMirror and the expression extensions, which no route needs on first paint.
const LazyInlineExpressionEditor = lazy(() =>
  import(
    /* webpackChunkName: "expression-editor" */
    "./InlineExpressionEditor"
  ).then(({ InlineExpressionEditor }) => ({ default: InlineExpressionEditor })),
);

export const InlineExpressionEditor = (props: InlineExpressionEditorProps) => (
  <Suspense fallback={<EmptyEditorFrame />}>
    <LazyInlineExpressionEditor {...props} />
  </Suspense>
);
