import { useMemo } from "react";
import { t } from "ttag";

import {
  useDeleteChannelMutation,
  useEditChannelMutation,
  useLazyGetChannelUsageInfoQuery,
} from "metabase/api/channel";
import { getErrorMessage } from "metabase/api/utils/errors";
import { useConfirmation, useMetadataToasts } from "metabase/common/hooks";
import { Modal } from "metabase/ui";
import type { NotificationChannel } from "metabase-types/api";

import {
  WebhookForm,
  type WebhookFormProps,
  handleFieldError,
} from "./WebhookForm";
import { buildAuthInfo, channelToForm, getDeleteWebhookMessage } from "./utils";

interface CreateWebhookModalProps {
  isOpen: boolean;
  onClose: () => void;
  channel: NotificationChannel;
}

export const EditWebhookModal = ({
  isOpen,
  onClose,
  channel,
}: CreateWebhookModalProps) => {
  const [editChannel] = useEditChannelMutation();
  const [deleteChannel, { isLoading: isDeletingChannel }] =
    useDeleteChannelMutation();
  const [fetchUsageInfo, { isFetching: isFetchingUsageInfo }] =
    useLazyGetChannelUsageInfoQuery();
  const { modalContent: confirmationModal, show: showConfirmation } =
    useConfirmation();
  const { sendErrorToast } = useMetadataToasts();

  const handleSumbit = async (vals: WebhookFormProps) => {
    return editChannel({
      id: channel.id,
      name: vals.name,
      description: vals.description,
      details: {
        url: vals.url,
        "fe-form-type": vals["fe-form-type"],
        "auth-method": vals["auth-method"],
        "auth-info": buildAuthInfo(vals),
      },
    })
      .unwrap()
      .then(() => {
        onClose();
      })
      .catch((e) => {
        handleFieldError(e);
      });
  };

  const handleDelete = async () => {
    const { data: usageInfo, error } = await fetchUsageInfo(channel.id);
    if (error || !usageInfo) {
      sendErrorToast(getErrorMessage(error));
      return;
    }

    showConfirmation({
      title: t`Delete this webhook?`,
      message: getDeleteWebhookMessage(usageInfo),
      confirmButtonText: t`Delete`,
      confirmButtonProps: { color: "negative" },
      onConfirm: async () => {
        try {
          await deleteChannel(channel.id).unwrap();
          onClose();
        } catch (deleteError) {
          sendErrorToast(getErrorMessage(deleteError));
        }
      },
    });
  };

  const initialValues = useMemo(
    () => ({
      url: channel.details.url,
      name: channel.name,
      description: channel.description,
      "auth-method": channel.details["auth-method"],
      // "auth-info": channel.details["auth-info"] || { "": "" },
      "fe-form-type": channel.details["fe-form-type"],
      ...channelToForm(channel),
    }),
    [channel],
  );

  return (
    <>
      <Modal
        density="relaxed"
        opened={isOpen}
        onClose={onClose}
        size="36rem"
        title={t`Edit this webhook`}
      >
        <WebhookForm
          onSubmit={handleSumbit}
          onCancel={onClose}
          onDelete={handleDelete}
          isDeleting={isFetchingUsageInfo || isDeletingChannel}
          initialValues={initialValues}
          submitLabel={t`Save changes`}
        />
      </Modal>
      {confirmationModal}
    </>
  );
};
