import { useMemo } from "react";

import { QueryEditorWithParameters } from "metabase/parameters/components/QueryEditorWithParameters";
import type { QueryEditorUiState } from "metabase/querying/editor/types";
import type * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";

import { getEditorOptions } from "./utils";

type MetricQueryEditorProps = {
  query: Lib.Query;
  /** The saved metric that the editor changes, or null for a new metric. */
  originalQuestion: Question | null;
  uiState: QueryEditorUiState;
  readOnly?: boolean;
  onChangeQuery: (query: Lib.Query) => void;
  onChangeUiState: (state: QueryEditorUiState) => void;
};

export function MetricQueryEditor({
  query,
  originalQuestion,
  uiState,
  readOnly = false,
  onChangeQuery,
  onChangeUiState,
}: MetricQueryEditorProps) {
  const uiOptions = useMemo(
    () => ({
      ...getEditorOptions(query, readOnly),
      requiredFilter: { originalQuestion },
    }),
    [query, readOnly, originalQuestion],
  );

  return (
    <QueryEditorWithParameters
      query={query}
      uiState={uiState}
      uiOptions={uiOptions}
      onChangeQuery={onChangeQuery}
      onChangeUiState={onChangeUiState}
    />
  );
}
