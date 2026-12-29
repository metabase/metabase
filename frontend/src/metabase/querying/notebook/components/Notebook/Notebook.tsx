import type { ComponentType } from "react";

import type { DataPickerValue } from "metabase/common/components/Pickers/DataPicker";
import type { RequiredFilterState } from "metabase/querying/required-filter";
import { useDispatch } from "metabase/redux";
import { setUIControls } from "metabase/redux/query-builder";
import { Box } from "metabase/ui";
import type Question from "metabase-lib/v1/Question";
import type { CardId } from "metabase-types/api";

import type {
  NotebookDataPickerOptions,
  NotebookQueryUpdateOptions,
  NotebookStepProps,
} from "../../types";
import { NotebookStepList } from "../NotebookStepList";

import { VisualizeButton } from "./VisualizationButton";
import { NotebookProvider } from "./context";

export type NotebookProps = {
  question: Question;
  isDirty: boolean;
  isRunnable: boolean;
  isResultDirty: boolean;
  reportTimezone: string;
  hasVisualizeButton?: boolean;
  updateQuestion: (
    question: Question,
    options?: NotebookQueryUpdateOptions,
  ) => Promise<void>;
  runQuestionQuery?: () => Promise<void>;
  setQueryBuilderMode?: (mode: string) => void;
  readOnly?: boolean;
  modelsFilterList?: DataPickerValue["model"][];
  dataPickerOptions?: NotebookDataPickerOptions;
  requiredFilter?: RequiredFilterState;
  editedQuestionId?: CardId;
  FilterBarStep?: ComponentType<NotebookStepProps>;
};

export const Notebook = ({
  updateQuestion,
  reportTimezone,
  readOnly,
  question,
  isDirty,
  isRunnable,
  isResultDirty,
  hasVisualizeButton = true,
  runQuestionQuery,
  setQueryBuilderMode,
  modelsFilterList,
  dataPickerOptions,
  requiredFilter,
  editedQuestionId,
  FilterBarStep,
}: NotebookProps) => {
  const dispatch = useDispatch();

  const handleUpdateQuestion = (
    question: Question,
    options?: NotebookQueryUpdateOptions,
  ): Promise<void> => {
    dispatch(setUIControls({ isModifiedFromNotebook: true }));
    return updateQuestion(question, options);
  };

  return (
    <NotebookProvider
      modelsFilterList={modelsFilterList}
      dataPickerOptions={dataPickerOptions}
      requiredFilter={requiredFilter}
      editedQuestionId={editedQuestionId}
      FilterBarStep={FilterBarStep}
    >
      <Box pos="relative" p={{ base: "1rem", sm: "2rem" }}>
        <NotebookStepList
          updateQuestion={handleUpdateQuestion}
          question={question}
          reportTimezone={reportTimezone}
          readOnly={readOnly}
        />
        {hasVisualizeButton && runQuestionQuery && (
          <VisualizeButton
            question={question}
            isDirty={isDirty}
            isRunnable={isRunnable}
            isResultDirty={isResultDirty}
            requiredFilterViolation={requiredFilter?.violation}
            updateQuestion={updateQuestion}
            runQuestionQuery={runQuestionQuery}
            setQueryBuilderMode={setQueryBuilderMode}
          />
        )}
      </Box>
    </NotebookProvider>
  );
};
