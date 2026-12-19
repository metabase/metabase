import { Suspense, lazy } from "react";

import { EmptyEditorFrame } from "./EmptyEditorFrame";
import type { FormulaDraftPopoverProps } from "./FormulaDraftPopover";
import { FormulaPopoverLayout } from "./FormulaPopoverLayout";

// The editor carries CodeMirror and the expression extensions, which no route needs on first paint.
const importFormulaDraftPopover = () =>
  import(
    /* webpackChunkName: "expression-editor" */
    "./FormulaDraftPopover"
  );

export const prefetchFormulaDraftPopover = () => {
  void importFormulaDraftPopover();
};

const LazyFormulaDraftPopover = lazy(() =>
  importFormulaDraftPopover().then(({ FormulaDraftPopover }) => ({
    default: FormulaDraftPopover,
  })),
);

export const FormulaDraftPopover = (props: FormulaDraftPopoverProps) => (
  <Suspense
    fallback={
      <FormulaPopoverLayout onBack={props.onBack}>
        <EmptyEditorFrame variant="popover" />
      </FormulaPopoverLayout>
    }
  >
    <LazyFormulaDraftPopover {...props} />
  </Suspense>
);
