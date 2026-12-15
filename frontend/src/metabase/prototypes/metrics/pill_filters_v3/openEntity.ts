import { createContext, useContext } from "react";

/** V7: opens a pill's measure or metric (`measure:1`, `metric:2`) in the page's side panel. */
export const OpenEntityContext = createContext<((id: string) => void) | null>(
  null,
);

export const useOpenEntity = () => useContext(OpenEntityContext);
