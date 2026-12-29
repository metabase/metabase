import { type ReactNode, createContext, useContext } from "react";

import type { AiFormulaGenerator } from "./types";

const AiFormulaGeneratorContext = createContext<AiFormulaGenerator | null>(
  null,
);

type AiFormulaGeneratorProviderProps = {
  generator: AiFormulaGenerator;
  children: ReactNode;
};

/** Without this provider, the expression editors offer code only. */
export function AiFormulaGeneratorProvider({
  generator,
  children,
}: AiFormulaGeneratorProviderProps) {
  return (
    <AiFormulaGeneratorContext.Provider value={generator}>
      {children}
    </AiFormulaGeneratorContext.Provider>
  );
}

export function useAiFormulaGenerator(): AiFormulaGenerator | null {
  return useContext(AiFormulaGeneratorContext);
}
