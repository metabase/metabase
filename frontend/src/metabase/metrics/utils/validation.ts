import { c } from "ttag";

import { getRequiredColumnName } from "metabase/querying/required-filter";
import * as Lib from "metabase-lib";
import { isSummable } from "metabase-lib/v1/types/utils/isa";
import type { Card } from "metabase-types/api";

export type ValidationResult = {
  isValid: boolean;
  errorMessage?: string;
};

export function getValidationResult(
  query: Lib.Query,
  requiredFilterViolation?: Lib.RequiredFilterViolation | null,
): ValidationResult {
  if (requiredFilterViolation != null) {
    const columnName = getRequiredColumnName(query, requiredFilterViolation);
    return {
      isValid: false,
      errorMessage: c("{0} is a column name")
        .t`Pick a value for ${columnName} to save this metric`,
    };
  }

  return { isValid: Lib.canSave(query, "metric") };
}

export function isNumericMetric(card: Card): boolean {
  return card.result_metadata?.some(isSummable) ?? false;
}
