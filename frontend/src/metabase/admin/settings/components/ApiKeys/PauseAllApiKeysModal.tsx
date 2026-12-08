import { useCallback } from "react";
import { msgid, ngettext, t } from "ttag";

import { useMetadataToasts } from "metabase/common/hooks";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
} from "metabase/forms";
import { Button, Modal, Stack, Text } from "metabase/ui";

import { usePauseAllApiKeysMutation } from "../../api/api-key";

export const PauseAllApiKeysModal = ({
  activeKeyCount,
  onClose,
}: {
  activeKeyCount: number;
  onClose: () => void;
}) => {
  const [pauseAllApiKeys] = usePauseAllApiKeysMutation();
  const { sendSuccessToast } = useMetadataToasts();

  const handlePauseAll = useCallback(async () => {
    const { paused } = await pauseAllApiKeys().unwrap();
    sendSuccessToast(
      ngettext(
        msgid`Paused ${paused} API key`,
        `Paused ${paused} API keys`,
        paused,
      ),
    );
    onClose();
  }, [onClose, pauseAllApiKeys, sendSuccessToast]);

  return (
    <Modal size="30rem" opened onClose={onClose} title={t`Pause all API keys?`}>
      <FormProvider initialValues={{}} onSubmit={handlePauseAll}>
        <Form>
          <Stack gap="sm">
            <Text>
              {ngettext(
                msgid`This will pause ${activeKeyCount} active API key. It will stop working until you resume it.`,
                `This will pause ${activeKeyCount} active API keys. They will stop working until you resume them.`,
                activeKeyCount,
              )}
            </Text>
            <Text>{t`Each paused key has to be resumed individually.`}</Text>
          </Stack>
          <Modal.Footer>
            <FormErrorMessage flex={1} />
            <Button onClick={onClose}>{t`Cancel`}</Button>
            <FormSubmitButton label={t`Pause all`} variant="filled" />
          </Modal.Footer>
        </Form>
      </FormProvider>
    </Modal>
  );
};
