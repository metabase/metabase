import { Suspense, lazy } from "react";

import { EmptyEditorFrame } from "./EmptyEditorFrame";
import type { FormulaDraftPopoverProps } from "./FormulaDraftPopover";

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
      <>
        {props.header}
        <EmptyEditorFrame variant="popover" />
      </>
    }
  >
    <LazyFormulaDraftPopover {...props} />
  </Suspense>
);
