import type { ReactNode } from "react";

import { DebouncedFrame } from "metabase/common/components/DebouncedFrame";
import type Question from "metabase-lib/v1/Question";
import type { CardId, Dataset, RawSeries } from "metabase-types/api";

import { QueryVisualization } from "../../../../components/QueryVisualization";

import S from "./QueryEditorVisualization.module.css";

type QueryEditorVisualizationProps = {
  question: Question;
  result: Dataset | null;
  rawSeries: RawSeries | null;
  editedQuestionId?: CardId;
  isNative: boolean;
  isRunnable: boolean;
  isRunning: boolean;
  isResultDirty: boolean;
  emptyStateMessage?: ReactNode;
  onRunQuery: () => Promise<void>;
  onCancelQuery: () => void;
};

export function QueryEditorVisualization({
  question,
  result,
  rawSeries,
  editedQuestionId,
  isNative,
  isRunnable,
  isRunning,
  isResultDirty,
  emptyStateMessage,
  onRunQuery,
  onCancelQuery,
}: QueryEditorVisualizationProps) {
  return (
    <DebouncedFrame className={S.root}>
      <QueryVisualization
        question={question}
        result={result}
        rawSeries={rawSeries}
        editedQuestionId={editedQuestionId}
        isRunnable={isRunnable}
        isRunning={isRunning}
        isDirty
        queryBuilderMode="dataset"
        isResultDirty={isResultDirty}
        isNativeEditorOpen={isNative}
        isDirtyStateShownForError={!isNative}
        emptyStateMessage={emptyStateMessage}
        runQuestionQuery={onRunQuery}
        cancelQuery={onCancelQuery}
      />
    </DebouncedFrame>
  );
}
