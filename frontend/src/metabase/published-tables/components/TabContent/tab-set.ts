import { createContext } from "react";

/**
 * PROTOTYPE: which version of the tabs other than Overview shows. "default"
 * is the tabs of the table in Data Studio; "consumption" is for people who
 * come to read the table, not to maintain it.
 */
export type TabSet = "default" | "consumption";

export const TabSetContext = createContext<TabSet>("default");
