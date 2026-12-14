import { useState } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { useMetadataToasts } from "metabase/common/hooks";
import type { DataTestType } from "metabase-types/api";

import { trackDataTestDeleted } from "../../analytics";
import { getDataTestTypeDefinition } from "../../test-types";
import type { DataTest } from "../../types";

type DataTestDeleteModalProps = {
  testType: DataTestType;
  test: DataTest;
  opened: boolean;
  onClose: () => void;
  onDeleted?: () => void;
};

export function DataTestDeleteModal({
  testType,
  test,
  opened,
  onClose,
  onDeleted,
}: DataTestDeleteModalProps) {
  const definition = getDataTestTypeDefinition(testType);
  const [deleteTest] = definition.useDeleteTestMutation();
  const { sendSuccessToast } = useMetadataToasts();
  const [deleteError, setDeleteError] = useState<string>();

  const handleClose = () => {
    setDeleteError(undefined);
    onClose();
  };

  const handleDelete = async () => {
    const { error } = await deleteTest(test.id);
    trackDataTestDeleted({
      testType,
      testId: test.id,
      result: error ? "failure" : "success",
    });
    if (error) {
      setDeleteError(getErrorMessage(error, t`Failed to delete the test`));
      return;
    }
    sendSuccessToast(t`Test deleted`);
    handleClose();
    onDeleted?.();
  };

  return (
    <ConfirmModal
      opened={opened}
      title={t`Delete ${test.name}?`}
      message={t`Its runs won't be shown anymore, and it will be removed from the test suites that include it.`}
      confirmButtonText={t`Delete`}
      errorMessage={deleteError}
      onConfirm={handleDelete}
      onClose={handleClose}
    />
  );
}
