import type { SkipToken } from "@reduxjs/toolkit/query";

import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import type { DataTestType } from "metabase-types/api";

import { getDataTestTypeDefinition } from "../../test-types";
import type { DataTestCanEditResult, DataTestSubjectId } from "../../types";

export function useCanEditDataTests(
  testType: DataTestType,
  subjectId: DataTestSubjectId | SkipToken,
): DataTestCanEditResult {
  const definition = getDataTestTypeDefinition(testType);
  const isWorktreeReadOnly = useSelector(getIsCurrentWorktreeReadOnly);
  const { canEdit, isLoading, error } = definition.useCanEditTests(subjectId);

  return { canEdit: canEdit && !isWorktreeReadOnly, isLoading, error };
}
