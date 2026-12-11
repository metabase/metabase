import type { Editor } from "@tiptap/core";
import type { Node as PmNode } from "@tiptap/pm/model";
import { createContext, useContext } from "react";

import type { FilterParts } from "../../types";

type FilterBarContextValue = {
  formatValues: (treeIndex: number, parts: FilterParts) => string;
  onNodeClick: (
    editor: Editor,
    node: PmNode,
    pos: number,
    event: MouseEvent,
  ) => void;
};

/*
 * Mostly for the components inside tiptap (node views): tiptap renders them
 * with its own props only, so they can't get anything from the Bar as props.
 */
export const FilterBarContext = createContext<FilterBarContextValue | null>(
  null,
);

export const useFilterBarContext = () => {
  const context = useContext(FilterBarContext);
  if (!context) {
    throw new Error("useFilterBarContext must be used within FilterBar");
  }
  return context;
};
