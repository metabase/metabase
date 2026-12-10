import { type ReactNode, createContext, useContext } from "react";

import type { FormulaGenerator } from "./types";

const FormulaGeneratorContext = createContext<FormulaGenerator | null>(null);

type FormulaGeneratorProviderProps = {
  generator: FormulaGenerator;
  children: ReactNode;
};

/** Without this provider, the expression editors offer code only. */
export function FormulaGeneratorProvider({
  generator,
  children,
}: FormulaGeneratorProviderProps) {
  return (
    <FormulaGeneratorContext.Provider value={generator}>
      {children}
    </FormulaGeneratorContext.Provider>
  );
}

export function useFormulaGenerator(): FormulaGenerator | null {
  return useContext(FormulaGeneratorContext);
}
