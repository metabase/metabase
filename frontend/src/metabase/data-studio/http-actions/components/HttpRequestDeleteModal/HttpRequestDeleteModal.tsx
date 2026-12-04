import { useState } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { useMetadataToasts } from "metabase/common/hooks";
import { List, Stack, Text } from "metabase/ui";
import type { HttpRequestUsage } from "metabase-types/api";

type HttpRequestDeleteModalProps = {
  name: string;
  usedBy: HttpRequestUsage[];
  onDelete: () => Promise<unknown>;
  onClose: () => void;
};

export function HttpRequestDeleteModal({
  name,
  usedBy,
  onDelete,
  onClose,
}: HttpRequestDeleteModalProps) {
  const { sendSuccessToast } = useMetadataToasts();
  const [errorMessage, setErrorMessage] = useState<string>();

  const handleConfirm = async () => {
    try {
      await onDelete();
      sendSuccessToast(t`${name} deleted`);
      onClose();
    } catch (error) {
      setErrorMessage(getErrorMessage(error));
    }
  };

  return (
    <ConfirmModal
      opened
      title={t`Delete ${name}?`}
      content={
        usedBy.length > 0 ? (
          <Stack gap="sm">
            <Text>{t`These actions use it and will see it as not set:`}</Text>
            <List>
              {usedBy.map((action) => (
                <List.Item key={action.id}>{action.name}</List.Item>
              ))}
            </List>
          </Stack>
        ) : undefined
      }
      message={
        usedBy.length > 0
          ? t`This can't be undone.`
          : t`No action uses it. This can't be undone.`
      }
      confirmButtonText={t`Delete`}
      errorMessage={errorMessage}
      onConfirm={handleConfirm}
      onClose={onClose}
    />
  );
}
