import { useMemo } from "react";
import { t } from "ttag";

import {
  useDeleteChannelMutation,
  useEditChannelMutation,
  useLazyGetChannelUsageInfoQuery,
} from "metabase/api/channel";
import { useConfirmation } from "metabase/common/hooks/use-confirmation";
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
  const [deleteChannel] = useDeleteChannelMutation();
  const [fetchUsageInfo] = useLazyGetChannelUsageInfoQuery();
  const { modalContent: confirmationModal, show: showConfirmation } =
    useConfirmation();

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
    const { data: usageInfo } = await fetchUsageInfo(channel.id);

    showConfirmation({
      title: t`Delete this webhook?`,
      message: getDeleteWebhookMessage(usageInfo),
      confirmButtonText: t`Delete`,
      confirmButtonProps: { color: "negative" },
      onConfirm: async () => {
        await deleteChannel(channel.id).unwrap();
        onClose();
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
          initialValues={initialValues}
          submitLabel={t`Save changes`}
        />
      </Modal>
      {confirmationModal}
    </>
  );
};
