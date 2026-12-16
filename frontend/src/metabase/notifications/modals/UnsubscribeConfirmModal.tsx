import { t } from "ttag";

import { Button, Modal, Text } from "metabase/ui";
import type { Notification } from "metabase-types/api";

type UnsubscribeConfirmModalProps = {
  payloadType?: Notification["payload_type"];
  onConfirm: () => void;
  onClose: () => void;
};

export const UnsubscribeConfirmModal = ({
  payloadType = "notification/card",
  onConfirm,
  onClose,
}: UnsubscribeConfirmModalProps) => (
  <Modal
    opened
    data-testid="alert-unsubscribe"
    title={t`Confirm you want to unsubscribe`}
    size="lg"
    onClose={onClose}
  >
    <Text c="text-secondary">
      {payloadType === "notification/dashboard"
        ? t`You’ll stop receiving this subscription from now on. Depending on your organization’s permissions you might need to ask a moderator to be re-added in the future.`
        : t`You’ll stop receiving this alert from now on. Depending on your organization’s permissions you might need to ask a moderator to be re-added in the future.`}
    </Text>
    <Modal.Footer>
      <Button onClick={onClose}>{t`Cancel`}</Button>
      <Button
        variant="filled"
        color="negative"
        onClick={onConfirm}
      >{t`Unsubscribe`}</Button>
    </Modal.Footer>
  </Modal>
);
