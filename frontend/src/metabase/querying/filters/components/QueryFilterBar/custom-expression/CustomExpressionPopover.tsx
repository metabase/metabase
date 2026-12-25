import { useMemo } from "react";

import { FormulaDraftPopover } from "metabase/querying/components/expressions/FormulaDraftEditor/lazy";
import * as Lib from "metabase-lib";

import type { CustomExpressionEditorProps } from "./types";

export const CustomExpressionPopover = ({
  query,
  stageIndex,
  clause,
  getDraftQuery,
  onApply,
  onClose,
  onBack,
  exitGuard,
}: CustomExpressionEditorProps) => {
  const availableColumns = useMemo(
    () => Lib.expressionableColumns(query, stageIndex),
    [query, stageIndex],
  );
  return (
    <FormulaDraftPopover
      query={query}
      stageIndex={stageIndex}
      expressionMode="filter"
      clause={clause}
      availableColumns={availableColumns}
      getDraftQuery={getDraftQuery}
      exitGuard={exitGuard}
      hasTools
      onBack={onBack ?? onClose}
      onApply={onApply}
      onCancel={onClose}
      onClose={onClose}
    />
  );
};
