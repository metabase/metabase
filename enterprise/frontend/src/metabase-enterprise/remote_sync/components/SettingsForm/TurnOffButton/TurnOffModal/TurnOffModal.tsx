import { t } from "ttag";

import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
} from "metabase/forms";
import { Button, FocusTrap, Modal, Text } from "metabase/ui";
import { useUpdateRemoteSyncSettingsMutation } from "metabase-enterprise/api";

import { trackRemoteSyncDeactivated } from "../../../../analytics";

type TurnOffModalProps = {
  onTurnOff: () => void;
  onClose: () => void;
};

export function TurnOffModal({ onTurnOff, onClose }: TurnOffModalProps) {
  return (
    <Modal title={t`Turn off git integration?`} opened onClose={onClose}>
      <FocusTrap.InitialFocus />
      <TurnOffForm onTurnOff={onTurnOff} onClose={onClose} />
    </Modal>
  );
}

type TurnOffFormProps = {
  onTurnOff: () => void;
  onClose: () => void;
};

function TurnOffForm({ onTurnOff, onClose }: TurnOffFormProps) {
  const [updateSettings] = useUpdateRemoteSyncSettingsMutation();

  const handleSubmit = async () => {
    await updateSettings({ "git-sync-url": null }).unwrap();
    trackRemoteSyncDeactivated();
    onTurnOff();
  };

  return (
    <FormProvider initialValues={{}} onSubmit={handleSubmit}>
      <Form>
        <Text>
          {t`Content stays on this instance, but it won't sync with the repository any more.`}
        </Text>
        <Modal.Footer>
          <FormErrorMessage flex={1} />
          <Button onClick={onClose}>{t`Cancel`}</Button>
          <FormSubmitButton
            label={t`Turn off`}
            variant="filled"
            color="negative"
          />
        </Modal.Footer>
      </Form>
    </FormProvider>
  );
}
