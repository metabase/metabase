import type { ReactNode } from "react";

import { AiFormulaGeneratorProvider } from "metabase/querying/notebook/components/AiFormulaGeneratorProvider";

import { useNotebookAiFormulaGenerator } from "./use-notebook-ai-formula-generator";

type NotebookAiFormulaGeneratorProviderProps = {
  children: ReactNode;
};

/**
 * The request state re-renders only this component, and not the notebook. A notebook
 * render builds new step queries, and a draft preview of a step ends when its query changes.
 */
export function NotebookAiFormulaGeneratorProvider({
  children,
}: NotebookAiFormulaGeneratorProviderProps) {
  const generator = useNotebookAiFormulaGenerator();
  return (
    <AiFormulaGeneratorProvider generator={generator}>
      {children}
    </AiFormulaGeneratorProvider>
  );
}
