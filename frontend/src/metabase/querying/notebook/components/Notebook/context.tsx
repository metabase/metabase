import {
  type PropsWithChildren,
  createContext,
  useContext,
  useMemo,
} from "react";

import type { DataPickerValue } from "metabase/common/components/Pickers/DataPicker";
import type { RequiredFilterState } from "metabase/querying/required-filter";
import type { CardId } from "metabase-types/api";

import type { NotebookDataPickerOptions } from "../../types";

export type NotebookContextType = {
  modelsFilterList: DataPickerValue["model"][];
  dataPickerOptions?: NotebookDataPickerOptions;
  /** The Table's required filter rule. Absent where the host does not apply it. */
  requiredFilter?: RequiredFilterState;
  /** The saved question that the notebook edits, sent with step previews. */
  editedQuestionId?: CardId;
};

export const NotebookContext = createContext<NotebookContextType | undefined>(
  undefined,
);

export const NotebookProvider = ({
  modelsFilterList = ["table", "card", "dataset", "metric"],
  dataPickerOptions,
  requiredFilter,
  editedQuestionId,
  children,
}: PropsWithChildren<Partial<NotebookContextType>>) => {
  const value = useMemo(
    () => ({
      modelsFilterList,
      dataPickerOptions,
      requiredFilter,
      editedQuestionId,
    }),
    [modelsFilterList, dataPickerOptions, requiredFilter, editedQuestionId],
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

export const useEditedQuestionId = () =>
  useContext(NotebookContext)?.editedQuestionId;
