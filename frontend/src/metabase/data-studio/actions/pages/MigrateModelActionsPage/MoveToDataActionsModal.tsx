import { t } from "ttag";
import * as Yup from "yup";

import { useUpdateActionMutation } from "metabase/api";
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
import type {
  Card,
  UpdateActionRequest,
  WritebackAction,
} from "metabase-types/api";

import {
  ACTION_COLLECTION_NAMESPACES,
  ACTION_COLLECTION_PICKER_OPTIONS,
} from "../../constants";

const VALIDATION_SCHEMA = Yup.object({
  collectionId: Yup.number().nullable().defined(),
});

type MoveToDataActionsValues = Yup.InferType<typeof VALIDATION_SCHEMA>;

const INITIAL_VALUES: MoveToDataActionsValues = { collectionId: null };

type MoveToDataActionsModalProps = {
  action: WritebackAction;
  card: Card;
  opened: boolean;
  onClose: () => void;
  onMove: () => void;
};

export function MoveToDataActionsModal({
  action,
  card,
  opened,
  onClose,
  onMove,
}: MoveToDataActionsModalProps) {
  const [updateAction] = useUpdateActionMutation();

  const handleSubmit = async ({ collectionId }: MoveToDataActionsValues) => {
    await updateAction(
      getMoveRequest(action, card, collectionId ?? null),
    ).unwrap();
    onClose();
    onMove();
  };

  return (
    <Modal
      density="relaxed"
      title={t`Move this action to data actions?`}
      opened={opened}
      onClose={onClose}
    >
      <FocusTrap.InitialFocus />
      <FormProvider
        initialValues={INITIAL_VALUES}
        validationSchema={VALIDATION_SCHEMA}
        onSubmit={handleSubmit}
      >
        <Form>
          <Stack gap="xl">
            <Text>
              {t`We'll move the action out of the model into a data actions folder. Dashboards that use the action keep using it.`}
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
              {t`Anyone who can view this folder can run this action.`}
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
              label={t`Move to data actions`}
              variant="filled"
            />
          </Modal.Footer>
        </Form>
      </FormProvider>
    </Modal>
  );
}

function getMoveRequest(
  action: WritebackAction,
  card: Card,
  collectionId: number | null,
): UpdateActionRequest {
  if (action.type === "implicit") {
    return {
      id: action.id,
      model_id: null,
      collection_id: collectionId,
      table_id: card.table_id ?? null,
    };
  }
  return { id: action.id, model_id: null, collection_id: collectionId };
}
