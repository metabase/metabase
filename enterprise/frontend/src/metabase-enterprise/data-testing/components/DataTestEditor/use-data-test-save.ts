import { useEffect, useState } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { useMetadataToasts } from "metabase/common/hooks";
import { useNavigate } from "metabase/router";
import type { DataTestType } from "metabase-types/api";

import { trackDataTestSaved } from "../../analytics";
import { getDataTestTypeDefinition } from "../../test-types";
import type { DataTestByType, DataTestSubjectId } from "../../types";

import { type DataTestDraft, getDataTestValues } from "./drafts";

export function useDataTestSave<K extends DataTestType>({
  testType,
  subjectId,
  test,
}: {
  testType: K;
  subjectId: DataTestSubjectId;
  test: DataTestByType[K] | undefined;
}) {
  const definition = getDataTestTypeDefinition(testType);
  const navigate = useNavigate();
  const { getTestUrl } = definition.useTestUrls();
  const { sendSuccessToast } = useMetadataToasts();
  const [createTest, { isLoading: isCreating }] =
    definition.useCreateTestMutation();
  const [updateTest, { isLoading: isUpdating }] =
    definition.useUpdateTestMutation();
  const [saveError, setSaveError] = useState<string>();
  const [savedTestUrl, setSavedTestUrl] = useState<string>();
  const isNew = test === undefined;

  useEffect(() => {
    if (savedTestUrl !== undefined) {
      navigate(savedTestUrl);
    }
  }, [savedTestUrl, navigate]);

  const saveTest = async (draft: DataTestDraft) => {
    const values = getDataTestValues(draft, definition.editor);
    const result = isNew
      ? await createTest(subjectId, values)
      : await updateTest(test.id, values);
    if (result.error !== undefined || result.data === undefined) {
      trackDataTestSaved({
        testType,
        testId: test?.id ?? null,
        isNew,
        result: "failure",
      });
      setSaveError(getErrorMessage(result.error, t`Failed to save the test`));
      return;
    }
    trackDataTestSaved({
      testType,
      testId: result.data.id,
      isNew,
      result: "success",
    });
    setSaveError(undefined);
    sendSuccessToast(isNew ? t`Test created` : t`Test saved`);
    setSavedTestUrl(getTestUrl(result.data));
  };

  return {
    saveTest,
    saveError,
    clearSaveError: () => setSaveError(undefined),
    isSaving: isCreating || isUpdating,
    isSaved: savedTestUrl !== undefined,
  };
}
