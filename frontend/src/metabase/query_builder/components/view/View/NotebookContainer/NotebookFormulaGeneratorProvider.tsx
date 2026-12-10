import type { ReactNode } from "react";

import { FormulaGeneratorProvider } from "metabase/querying/notebook/components/FormulaGeneratorProvider";

import { useNotebookFormulaGenerator } from "./use-notebook-formula-generator";

type NotebookFormulaGeneratorProviderProps = {
  children: ReactNode;
};

/**
 * Lets the notebook's custom column editor ask Metabot for formulas.
 *
 * The request state re-renders only this component, and not the notebook. A notebook
 * render builds new step queries, and a draft preview of a step ends when its query changes.
 */
export function NotebookFormulaGeneratorProvider({
  children,
}: NotebookFormulaGeneratorProviderProps) {
  const generator = useNotebookFormulaGenerator();
  return (
    <FormulaGeneratorProvider generator={generator}>
      {children}
    </FormulaGeneratorProvider>
  );
}
