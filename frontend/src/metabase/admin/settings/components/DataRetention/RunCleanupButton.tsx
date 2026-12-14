import { useState } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { useToast } from "metabase/common/hooks";
import { useConfirmation } from "metabase/common/hooks/use-confirmation";
import { Button, Tooltip } from "metabase/ui";

import type { CleanupRun, DataRetentionSettings } from "./types";
import { getCleanupConfirmationMessage, getDeletedRowsMessage } from "./utils";

type RunCleanupButtonProps = {
  savedSettings: DataRetentionSettings;
  hasUnsavedChanges: boolean;
  onRunCleanup: () => Promise<CleanupRun>;
};

export function RunCleanupButton({
  savedSettings,
  hasUnsavedChanges,
  onRunCleanup,
}: RunCleanupButtonProps) {
  const [isRunning, setIsRunning] = useState(false);
  const [sendToast] = useToast();
  const { show: showConfirmation, modalContent } = useConfirmation();
  const confirmationMessage = getCleanupConfirmationMessage(savedSettings);
  const disabledReason = getDisabledReason(
    hasUnsavedChanges,
    confirmationMessage,
  );

  const runCleanup = async () => {
    setIsRunning(true);
    try {
      const { deletedRowCount } = await onRunCleanup();
      sendToast({ message: getDeletedRowsMessage(deletedRowCount) });
    } catch (error) {
      sendToast({
        message: getErrorMessage(error, t`Couldn't run the cleanup`),
        variant: "negative",
      });
    } finally {
      setIsRunning(false);
    }
  };

  const handleClick = () => {
    if (confirmationMessage === null) {
      return;
    }
    showConfirmation({
      title: t`Run cleanup now?`,
      message: confirmationMessage,
      confirmButtonText: t`Run cleanup`,
      onConfirm: runCleanup,
    });
  };

  return (
    <>
      <Tooltip label={disabledReason} disabled={disabledReason === null}>
        <Button
          flex="none"
          loading={isRunning}
          disabled={disabledReason !== null}
          onClick={handleClick}
        >
          {t`Run cleanup now`}
        </Button>
      </Tooltip>
      {modalContent}
    </>
  );
}

function getDisabledReason(
  hasUnsavedChanges: boolean,
  confirmationMessage: string | null,
): string | null {
  if (hasUnsavedChanges) {
    return t`Save your changes first`;
  }
  if (confirmationMessage === null) {
    return t`There's nothing to delete while everything is kept forever`;
  }
  return null;
}
