import { t } from "ttag";

import type { HttpRequestUsage } from "metabase-types/api";

import { ChangeConfirmModal } from "../ChangeConfirmModal";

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
  return (
    <ChangeConfirmModal
      title={t`Delete ${name}?`}
      affected={{
        label: t`These actions use it and will see it as not set:`,
        items: usedBy,
      }}
      message={
        usedBy.length > 0
          ? t`This can't be undone.`
          : t`No action uses it. This can't be undone.`
      }
      confirmButtonText={t`Delete`}
      successMessage={t`${name} deleted`}
      onConfirm={onDelete}
      onClose={onClose}
    />
  );
}
