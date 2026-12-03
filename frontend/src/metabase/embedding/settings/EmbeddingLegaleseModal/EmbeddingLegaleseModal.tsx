import { useState } from "react";
import { t } from "ttag";

import { useUpdateSettingsMutation } from "metabase/settings";
import { Button, Modal, type ModalProps, Text } from "metabase/ui";

type EmbeddingLegaleseModalProps = ModalProps & {
  settingKey: "enable-embedding-modular" | "enable-embedding-sdk";
};

export const EmbeddingLegaleseModal = ({
  opened,
  onClose,
  settingKey,
}: EmbeddingLegaleseModalProps) => {
  const [hasError, setHasError] = useState(false);
  const [updateSettings, { isLoading }] = useUpdateSettingsMutation();

  const onAccept = async () => {
    setHasError(false);
    const result = await updateSettings({
      [settingKey]: true,
      "show-modular-embed-terms": false,
    });

    if (result.error) {
      setHasError(true);
      return;
    }
    onClose();
  };

  const handleClose = () => {
    setHasError(false);
    onClose();
  };

  return (
    <Modal
      title={t`Each end user needs their own Metabase account`}
      onClose={handleClose}
      opened={opened}
      size={670}
      withCloseButton={false}
      closeOnClickOutside={false}
      closeOnEscape={!isLoading}
    >
      <Text>{t`When you embed Metabase, each person who uses your app needs their own Metabase account. That's because sharing a single account between users is a security risk. Filtering data on the client side doesn't solve it, since anyone with that account's token can reach anything the account can see. Additionally, we consider shared accounts to be unfair usage.`}</Text>
      {hasError && (
        <Text role="alert" c="feedback-negative" mt="sm">
          {t`Couldn't enable embedding. Please try again.`}
        </Text>
      )}
      <Modal.Footer>
        <Button
          onClick={handleClose}
          variant="default"
          disabled={isLoading}
        >{t`Cancel`}</Button>
        <Button
          onClick={onAccept}
          variant="filled"
          data-is-loading={isLoading}
          loading={isLoading}
        >{t`Agree`}</Button>
      </Modal.Footer>
    </Modal>
  );
};
