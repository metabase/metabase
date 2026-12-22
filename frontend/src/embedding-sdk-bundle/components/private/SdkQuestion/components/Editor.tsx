import { useMemo } from "react";

import { useSdkQuestionContext } from "embedding-sdk-bundle/components/private/SdkQuestion/context";
import { useListDatabasesQuery } from "metabase/api";
import { useQuestionFromCard } from "metabase/metadata-store";
import {
  isQuestionDirty,
  isQuestionRunnable,
} from "metabase/querying/common/utils/question";
import { Notebook as QBNotebook } from "metabase/querying/notebook/components/Notebook";
import {
  getPreExistingQuestionId,
  getRequiredFilterState,
} from "metabase/querying/required-filter";
import { useSelector } from "metabase/redux";
import { getSetting } from "metabase/settings";
import { ScrollArea } from "metabase/ui";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { QueryEditorAndResults } from "./QueryEditorAndResults";

/**
 * @interface
 * @expand
 * @category InteractiveQuestion
 */
export type EditorProps = {
  /**
   * Callback function executed when changes are applied
   */
  onApply?: () => void;
  hasVisualizeButton?: boolean;
};

/**
 * Advanced query editor that provides full access to question configuration.
 * Includes filtering, aggregation, custom expressions, and joins.
 *
 * @function
 * @category InteractiveQuestion
 * @param props
 */
export const Editor = ({
  onApply = () => {},
  hasVisualizeButton = true,
}: EditorProps) => {
  // Loads databases and metadata so we can show notebook steps for the selected data source
  useListDatabasesQuery();

  const {
    question: rawQuestion,
    originalQuestion,
    updateQuestion,
    queryQuestion,
  } = useSdkQuestionContext();

  const question = useQuestionFromCard(rawQuestion?.card());

  const isDirty = useMemo(() => {
    return isQuestionDirty(question, originalQuestion);
  }, [question, originalQuestion]);

  const requiredFilter = useMemo(
    () => question && getRequiredFilterState(question, originalQuestion),
    [question, originalQuestion],
  );

  const isRunnable = useMemo(() => {
    return isQuestionRunnable(question, isDirty) && !requiredFilter?.violation;
  }, [question, isDirty, requiredFilter]);

  const reportTimezone = useSelector((state) =>
    getSetting(state, "report-timezone-long"),
  );

  if (!question) {
    return null;
  }

  return Lib.queryDisplayInfo(question.query()).isNative ? (
    <QueryEditorAndResults
      question={question}
      hasVisualizeButton={hasVisualizeButton}
      isDirty={isDirty}
      updateQuestion={async (nextQuestion: Question) =>
        await updateQuestion(nextQuestion, { run: false })
      }
      runQuestionQuery={async () => {
        onApply();
        await queryQuestion();
      }}
    />
  ) : (
    <ScrollArea w="100%" h="100%">
      <QBNotebook
        question={question}
        isDirty={isDirty}
        isRunnable={isRunnable}
        // the visualization button relies on this boolean
        isResultDirty={true}
        reportTimezone={reportTimezone}
        readOnly={false}
        updateQuestion={async (nextQuestion: Question) =>
          await updateQuestion(nextQuestion, { run: false })
        }
        runQuestionQuery={async () => {
          onApply();
          await queryQuestion();
        }}
        setQueryBuilderMode={() => {}}
        hasVisualizeButton={hasVisualizeButton}
        requiredFilter={requiredFilter}
        editedQuestionId={getPreExistingQuestionId(originalQuestion, question)}
      />
    </ScrollArea>
  );
};
