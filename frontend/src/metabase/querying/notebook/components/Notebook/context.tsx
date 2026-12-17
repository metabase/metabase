import {
  type PropsWithChildren,
  createContext,
  useContext,
  useMemo,
} from "react";

import type { DataPickerValue } from "metabase/common/components/Pickers/DataPicker";
import type { RequiredFilterState } from "metabase/querying/required-filter";

import type { NotebookDataPickerOptions } from "../../types";

export type NotebookContextType = {
  modelsFilterList: DataPickerValue["model"][];
  dataPickerOptions?: NotebookDataPickerOptions;
  /** The Table's required filter rule. Absent where the host does not apply it. */
  requiredFilter?: RequiredFilterState;
};

export const NotebookContext = createContext<NotebookContextType | undefined>(
  undefined,
);

export const NotebookProvider = ({
  modelsFilterList = ["table", "card", "dataset", "metric"],
  dataPickerOptions,
  requiredFilter,
  children,
}: PropsWithChildren<Partial<NotebookContextType>>) => {
  const value = useMemo(
    () => ({ modelsFilterList, dataPickerOptions, requiredFilter }),
    [modelsFilterList, dataPickerOptions, requiredFilter],
  );

  return (
    <NotebookContext.Provider value={value}>
      {children}
    </NotebookContext.Provider>
  );
};

export const useNotebookContext = () => {
  const context = useContext(NotebookContext);
  if (context === undefined) {
    throw new Error(
      "useNotebookContext must be used within a NotebookProvider",
    );
  }
  return context;
};

/** The required filter rule of the enclosing notebook, or undefined outside one or where the host does not apply it. */
export const useRequiredFilterState = () =>
  useContext(NotebookContext)?.requiredFilter;
