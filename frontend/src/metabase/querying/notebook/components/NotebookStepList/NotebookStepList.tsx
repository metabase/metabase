import { useCallback, useMemo, useState } from "react";

import { hasPrimarySource } from "metabase/querying/common/utils";
import { getQuestionSteps } from "metabase/querying/notebook/utils/steps";
import type { Query } from "metabase-lib";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import type {
  NotebookStep as INotebookStep,
  NotebookQueryUpdateOptions,
  OpenSteps,
} from "../../types";
import { useNotebookEditor } from "../NotebookEditorProvider";
import { NotebookStep } from "../NotebookStep";

interface NotebookStepListProps {
  className?: string;
  question: Question;
  sourceQuestion?: Question;
  reportTimezone: string;
  updateQuestion: (
    question: Question,
    options?: NotebookQueryUpdateOptions,
  ) => Promise<void>;
  readOnly?: boolean;
}

function getInitialOpenSteps(question: Question, readOnly: boolean): OpenSteps {
  const query = question.query();
  const isNew = !readOnly && !hasPrimarySource(query);

  if (isNew) {
    return {
      "0:filter": true,
      "0:summarize": true,
    };
  }

  return {};
}

export function NotebookStepList({
  question,
  reportTimezone,
  updateQuestion,
  readOnly = false,
}: NotebookStepListProps) {
  const databaseInfo = Lib.databaseDisplayInfo(question.query());
  const [openSteps, setOpenSteps] = useState<OpenSteps>(
    getInitialOpenSteps(question, readOnly),
  );
  const [lastOpenedStep, setLastOpenedStep] = useState<
    INotebookStep["id"] | null
  >(null);

  const { activeEditor } = useNotebookEditor();
  const editorStepId = activeEditor?.stepId;

  const steps = useMemo(() => {
    if (!question) {
      return [];
    }
    // a step stays while its inline editor is open, even when its last clause is removed
    const visibleSteps =
      editorStepId !== undefined
        ? { ...openSteps, [editorStepId]: true }
        : openSteps;
    return getQuestionSteps(question, databaseInfo ?? undefined, visibleSteps);
  }, [databaseInfo, question, openSteps, editorStepId]);

  const handleStepOpen = useCallback((id: INotebookStep["id"]) => {
    setOpenSteps((openSteps) => ({ ...openSteps, [id]: true }));
    setLastOpenedStep(id);
  }, []);

  const handleStepClose = useCallback(
    (id: INotebookStep["id"]) => {
      if (openSteps[id]) {
        setOpenSteps((openSteps) => ({ ...openSteps, [id]: false }));
      }
      setLastOpenedStep((lastOpenedStep) =>
        lastOpenedStep === id ? null : lastOpenedStep,
      );
    },
    [openSteps],
  );

  const handleQueryChange = useCallback(
    async (
      query: Query,
      step: INotebookStep,
      options: NotebookQueryUpdateOptions = {},
    ) => {
      if (options.keepOpen) {
        // the step may be visible only because it has clauses (e.g. a saved
        // question), so removing the last one would hide it unless it's open;
        // set before updating so the step never unmounts in between
        setOpenSteps((openSteps) => ({ ...openSteps, [step.id]: true }));
      }
      const updatedQuestion = question.setQuery(Lib.dropEmptyStages(query));
      await updateQuestion(updatedQuestion, options);

      if (!options.keepOpen) {
        // mark the step as "closed" since we can assume
        // it's been added or removed by the updateQuery
        handleStepClose(step.id);
      }
    },
    [question, updateQuestion, handleStepClose],
  );

  if (!question) {
    return null;
  }

  return (
    <>
      {steps.map((step, index) => {
        const isLast = index === steps.length - 1;
        const isLastOpened = lastOpenedStep === step.id;
        const onChange = async (
          query: Query,
          options?: NotebookQueryUpdateOptions,
        ) => {
          await handleQueryChange(query, step, options);
        };

        return (
          <NotebookStep
            key={step.id}
            step={step}
            isLastStep={isLast}
            isLastOpened={isLastOpened}
            reportTimezone={reportTimezone}
            updateQuery={onChange}
            openStep={handleStepOpen}
            readOnly={readOnly}
          />
        );
      })}
    </>
  );
}
