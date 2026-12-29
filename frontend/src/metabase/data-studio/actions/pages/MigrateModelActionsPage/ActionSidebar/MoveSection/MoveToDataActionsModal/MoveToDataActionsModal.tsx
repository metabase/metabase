import { useMemo } from "react";
import { t } from "ttag";
import * as Yup from "yup";

import { useConvertActionMutation } from "metabase/api";
import FormCollectionPicker from "metabase/common/collections/containers/FormCollectionPicker";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
} from "metabase/forms";
import {
  Alert,
  Button,
  FocusTrap,
  Icon,
  Input,
  Modal,
  Stack,
  Text,
} from "metabase/ui";
import type { Card, WritebackAction } from "metabase-types/api";

import {
  ACTION_COLLECTION_NAMESPACES,
  ACTION_COLLECTION_PICKER_OPTIONS,
} from "../../../../../constants";

type MoveToDataActionsValues = Yup.InferType<
  ReturnType<typeof getValidationSchema>
>;

const INITIAL_VALUES: MoveToDataActionsValues = { collectionId: null };

type MoveToDataActionsModalProps = {
  action: WritebackAction;
  card: Card;
  opened: boolean;
  onMove: () => void;
  onClose: () => void;
};

export function MoveToDataActionsModal({
  action,
  card,
  opened,
  onMove,
  onClose,
}: MoveToDataActionsModalProps) {
  return (
    <Modal
      density="relaxed"
      title={t`Convert this action to a data action?`}
      opened={opened}
      onClose={onClose}
    >
      <FocusTrap.InitialFocus />
      <MoveToDataActionsForm
        action={action}
        card={card}
        onMove={onMove}
        onClose={onClose}
      />
    </Modal>
  );
}

type MoveToDataActionsFormProps = {
  action: WritebackAction;
  card: Card;
  onMove: () => void;
  onClose: () => void;
};

function MoveToDataActionsForm({
  action,
  card,
  onMove,
  onClose,
}: MoveToDataActionsFormProps) {
  const [convertAction] = useConvertActionMutation();
  const validationSchema = useMemo(getValidationSchema, []);

  const handleSubmit = async ({ collectionId }: MoveToDataActionsValues) => {
    await convertAction({
      id: action.id,
      collection_id: collectionId ?? null,
    }).unwrap();
    onMove();
    onClose();
  };

  return (
    <FormProvider
      initialValues={INITIAL_VALUES}
      validationSchema={validationSchema}
      onSubmit={handleSubmit}
    >
      <Form>
        <Stack gap="xl">
          <Text>
            {t`We'll move the action out of the model into a data actions folder. Dashboards that use the action keep its buttons, and only people who can view the folder can run them.`}
          </Text>
          <FormCollectionPicker
            name="collectionId"
            title={t`Folder to save this action in`}
            style={{ marginBottom: 0 }}
            collectionPickerModalProps={{
              namespaces: ACTION_COLLECTION_NAMESPACES,
              options: ACTION_COLLECTION_PICKER_OPTIONS,
            }}
          />
          <Input.Wrapper label={t`Model this action belongs to`}>
            <Text>{card.name}</Text>
          </Input.Wrapper>
          <Alert variant="light" icon={<Icon name="info" />}>
            <Stack gap="sm">
              <Text>
                {t`Anyone who can view this folder and has access to the action's database can run this action.`}
              </Text>
              {action.public_uuid != null && (
                <Text>{t`The action's public link keeps working.`}</Text>
              )}
            </Stack>
          </Alert>
        </Stack>
        <Modal.Footer>
          <FormErrorMessage flex={1} />
          <Button
            variant="subtle"
            color="neutral"
            onClick={onClose}
          >{t`Cancel`}</Button>
          <FormSubmitButton
            label={t`Convert to a data action`}
            variant="filled"
          />
        </Modal.Footer>
      </Form>
    </FormProvider>
  );
}

function getValidationSchema() {
  return Yup.object({
    collectionId: Yup.number().nullable().defined(),
  });
}
