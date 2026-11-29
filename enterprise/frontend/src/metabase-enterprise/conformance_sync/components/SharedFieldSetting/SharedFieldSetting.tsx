import { useDisclosure } from "@mantine/hooks";
import { msgid, ngettext, t } from "ttag";

import { useUpdateFieldMutation } from "metabase/api";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { useMetadataToasts } from "metabase/common/hooks";
import type { SharedFieldSettingProps } from "metabase/plugins";

import { SharedFieldPicker } from "../SharedFieldPicker";

/**
 * The setting that makes a field of a table that repeats in each schema a Shared Field, with a confirmation before
 * the values of all the tables are shared. Renders nothing for a table that is not in a SHARD group.
 */
export function SharedFieldSetting({
  field,
  tenantGroup,
  disabled,
}: SharedFieldSettingProps) {
  const id = field.id;
  const tableCount = tenantGroup?.member_count ?? 0;
  const [isModalOpen, { close: closeModal, open: openModal }] = useDisclosure();
  const [updateField] = useUpdateFieldMutation();
  const { sendErrorToast, sendSuccessToast, sendUndoToast } =
    useMetadataToasts();

  if (tenantGroup == null) {
    return null;
  }

  const updateSharing = async (isShared: boolean) => {
    const { error } = await updateField({ id, is_shared: isShared });

    if (error) {
      sendErrorToast(
        isForbidden(error)
          ? t`You need permission to manage the metadata of all ${tableCount} shards to change how ${field.display_name} is shared`
          : t`Failed to update sharing of ${field.display_name}`,
      );
    } else {
      sendSuccessToast(
        t`Sharing of ${field.display_name} updated`,
        async () => {
          const { error } = await updateField({ id, is_shared: !isShared });
          sendUndoToast(error);
        },
      );
    }
  };

  const handleChange = (isShared: boolean) => {
    if (isShared === Boolean(field.is_shared)) {
      return;
    }

    // sharing shows the values of each table to the people who can see any of them, so ask first
    if (isShared) {
      openModal();
    } else {
      updateSharing(false);
    }
  };

  const handleConfirm = async () => {
    closeModal();
    await updateSharing(true);
  };

  return (
    <>
      <SharedFieldPicker
        description={
          field.is_shared
            ? t`This field has one type, one formatting, and one list of values in all shards.`
            : t`Each shard keeps its own list of values for this field.`
        }
        disabled={disabled}
        label={t`Values`}
        tableCount={tableCount}
        value={Boolean(field.is_shared)}
        onChange={handleChange}
      />

      <ConfirmModal
        confirmButtonText={t`Share values`}
        message={ngettext(
          msgid`People who can see this table will see the values of this field from all ${tableCount} shard. Don't share a field that holds data of one shard only, such as customer names.`,
          `People who can see this table in one of these ${tableCount} shards will see the values of this field from all of them. Don't share a field that holds data of one shard only, such as customer names.`,
          tableCount,
        )}
        opened={isModalOpen}
        title={t`Share the values of ${field.display_name}?`}
        onClose={closeModal}
        onConfirm={handleConfirm}
      />
    </>
  );
}

function isForbidden(error: unknown): boolean {
  return (
    typeof error === "object" &&
    error != null &&
    "status" in error &&
    error.status === 403
  );
}
