import { t } from "ttag";

import { Button, Modal, Text } from "metabase/ui";
import type { Notification } from "metabase-types/api";

type DeleteAlertConfirmModalProps = {
  title?: string;
  payloadType?: Notification["payload_type"];
  onConfirm: () => void;
  onClose: () => void;
};

export const DeleteAlertConfirmModal = ({
  title,
  payloadType = "notification/card",
  onConfirm,
  onClose,
}: DeleteAlertConfirmModalProps) => (
  <Modal
    opened
    data-testid="alert-delete"
    title={title || getDefaultTitle(payloadType)}
    size="lg"
    onClose={onClose}
  >
    <Text c="text-secondary">{t`This can't be undone.`}</Text>
    <Modal.Footer>
      <Button onClick={onClose}>{t`Cancel`}</Button>
      <Button
        variant="filled"
        color="negative"
        onClick={onConfirm}
      >{t`Delete it`}</Button>
    </Modal.Footer>
  </Modal>
);

const getDefaultTitle = (payloadType: Notification["payload_type"]) =>
  payloadType === "notification/dashboard"
    ? t`Delete this subscription?`
    : t`Delete this alert?`;
