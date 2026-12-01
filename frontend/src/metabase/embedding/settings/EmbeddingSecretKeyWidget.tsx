import { useState } from "react";
import { t } from "ttag";

import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { SecretKeyModal } from "metabase/forms/components/FormSecretKey";
import { useAdminSetting } from "metabase/settings";
import {
  SetByEnvVarWrapper,
  SettingHeader,
} from "metabase/settings-components";
import { Box, Button, Flex, TextInput } from "metabase/ui";

export const EmbeddingSecretKeyWidget = () => {
  const [openModal, setOpenModal] = useState<
    "confirm-regenerate" | "create-key" | "store-new-key" | null
  >(null);
  const { updateSetting, settingDetails } = useAdminSetting(
    "embedding-secret-key",
  );
  const embeddingSecretKey = settingDetails?.value ?? "";
  const closeModal = () => setOpenModal(null);

  const saveSecretKey = async (secretKey: string) => {
    const response = await updateSetting({
      key: "embedding-secret-key",
      value: secretKey,
    });
    if (!response.error) {
      closeModal();
    }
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
          <TextInput value={embeddingSecretKey} readOnly w="100%" />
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
                onConfirm={() => {
                  setOpenModal("store-new-key");
                }}
                onClose={closeModal}
              />
            </>
          ) : (
            <Button
              variant="filled"
              onClick={() => setOpenModal("create-key")}
              style={{ flexShrink: 0 }}
            >{t`Generate key`}</Button>
          )}
        </Flex>
      </SetByEnvVarWrapper>
      {(openModal === "create-key" || openModal === "store-new-key") && (
        <SecretKeyModal
          title={
            openModal === "create-key"
              ? t`Create a secret key`
              : t`Store your new key`
          }
          confirmLabel={openModal === "create-key" ? t`Create` : t`Done`}
          withCancelButton={openModal === "create-key"}
          onConfirm={saveSecretKey}
          onClose={closeModal}
        />
      )}
    </Box>
  );
};
