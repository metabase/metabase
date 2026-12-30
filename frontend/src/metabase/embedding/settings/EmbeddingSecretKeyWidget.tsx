import { useState } from "react";
import { t } from "ttag";

import { useLazyGenerateRandomTokenQuery } from "metabase/api/util";
import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { CopyTextInput } from "metabase/common/components/CopyTextInput";
import { useMetadataToasts } from "metabase/common/hooks";
import { useAdminSetting } from "metabase/settings";
import {
  SetByEnvVarWrapper,
  SettingHeader,
} from "metabase/settings-components";
import { Box, Button, Flex, Modal, Stack, Text, TextInput } from "metabase/ui";

export const EmbeddingSecretKeyWidget = () => {
  const [openModal, setOpenModal] = useState<
    "confirm-regenerate" | "new-key" | null
  >(null);
  const [newSecretKey, setNewSecretKey] = useState("");
  const [isSaving, setIsSaving] = useState(false);
  const { updateSetting, settingDetails, isFetching } = useAdminSetting(
    "embedding-secret-key",
  );
  const [generateRandomToken] = useLazyGenerateRandomTokenQuery();
  const { sendErrorToast } = useMetadataToasts();
  const embeddingSecretKey = settingDetails?.value ?? "";
  const closeModal = () => setOpenModal(null);

  const generateAndSaveKey = async () => {
    setIsSaving(true);
    try {
      const { token } = await generateRandomToken().unwrap();
      const response = await updateSetting({
        key: "embedding-secret-key",
        value: token,
      });
      if (response.error) {
        closeModal();
        return;
      }
      setNewSecretKey(token);
      setOpenModal("new-key");
    } catch {
      sendErrorToast(t`Error generating secret key.`);
      closeModal();
    } finally {
      setIsSaving(false);
    }
  };

  const closeNewKeyModal = () => {
    setNewSecretKey("");
    closeModal();
  };

  return (
    <Box data-testid="embedding-secret-key-setting">
      <SettingHeader
        id="embedding-secret-key"
        title={t`Secret key for guest embeds`}
        titleProps={{ fz: "lg", mb: "xxs" }}
        description={t`Standalone Embed Secret Key used to sign JSON Web Tokens for requests to /api/embed endpoints. This lets you create a secure environment limited to specific users or organizations.`}
      />
      <SetByEnvVarWrapper
        settingDetails={settingDetails}
        settingKey="embedding-secret-key"
      >
        <Flex gap="lg" w="100%">
          <TextInput
            value={embeddingSecretKey}
            readOnly
            variant="read-only"
            w="100%"
          />
          {embeddingSecretKey ? (
            <>
              <Button
                onClick={() => setOpenModal("confirm-regenerate")}
                style={{ flexShrink: 0 }}
              >{t`Regenerate key`}</Button>
              <ConfirmModal
                opened={openModal === "confirm-regenerate"}
                title={t`Regenerate embedding key?`}
                content={t`This will cause existing embeds to stop working until they are updated with the new key.`}
                confirmButtonText={t`Regenerate`}
                confirmButtonProps={{ loading: isSaving }}
                closeButtonProps={{ disabled: isSaving }}
                onConfirm={generateAndSaveKey}
                onClose={closeModal}
              />
            </>
          ) : (
            <Button
              variant="filled"
              loading={isSaving}
              disabled={!settingDetails || isFetching}
              onClick={generateAndSaveKey}
              style={{ flexShrink: 0 }}
            >{t`Generate key`}</Button>
          )}
        </Flex>
      </SetByEnvVarWrapper>
      {openModal === "new-key" && (
        <NewSecretKeyModal
          secretKey={newSecretKey}
          onClose={closeNewKeyModal}
        />
      )}
    </Box>
  );
};

const NewSecretKeyModal = ({
  secretKey,
  onClose,
}: {
  secretKey: string;
  onClose: () => void;
}) => (
  <Modal
    opened
    onClose={onClose}
    title={t`Copy and save this secret key`}
    // The key is saved but never shown again, so only "Done" closes this.
    withCloseButton={false}
    closeOnClickOutside={false}
    closeOnEscape={false}
  >
    <Stack gap="xl">
      <Text>{t`Store this key somewhere safe. For security reasons, we can't show it to you again.`}</Text>
      <CopyTextInput aria-label={t`New secret key`} value={secretKey} />
    </Stack>
    <Modal.Footer>
      <Button data-autofocus onClick={onClose} variant="filled">
        {t`Done`}
      </Button>
    </Modal.Footer>
  </Modal>
);
