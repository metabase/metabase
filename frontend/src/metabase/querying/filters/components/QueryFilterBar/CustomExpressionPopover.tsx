import { useMemo } from "react";

import { useExpressionListSlot } from "metabase/querying/components/expressions/ExpressionListSlot";
import { FormulaDraftPopover } from "metabase/querying/components/expressions/FormulaDraftEditor/lazy";
import * as Lib from "metabase-lib";

import type { CustomExpressionEditorProps } from "./CustomExpression";

export const CustomExpressionPopover = ({
  query,
  stageIndex,
  clause,
  getDraftQuery,
  onApply,
  onClose,
}: CustomExpressionEditorProps) => {
  const expressionListContainer = useExpressionListSlot();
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
      expressionListContainer={expressionListContainer}
      onBack={onClose}
      onApply={(clause) => onApply({ clause })}
      onCancel={onClose}
      onClose={onClose}
    />
  );
};
