import { jt, t } from "ttag";

import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
} from "metabase/forms";
import { Button, FocusTrap, Modal, Text } from "metabase/ui";
import { useDeleteTableRemappingMutation } from "metabase-enterprise/api";
import type { RemoteSyncTableRemapping } from "metabase-types/api";

import { getTableLabel } from "../utils";

type DeleteTableRemappingModalProps = {
  remapping: RemoteSyncTableRemapping;
  onClose: () => void;
};

export function DeleteTableRemappingModal({
  remapping,
  onClose,
}: DeleteTableRemappingModalProps) {
  return (
    <Modal title={t`Delete this table remapping?`} opened onClose={onClose}>
      <FocusTrap.InitialFocus />
      <DeleteTableRemappingForm remapping={remapping} onClose={onClose} />
    </Modal>
  );
}

function DeleteTableRemappingForm({
  remapping,
  onClose,
}: DeleteTableRemappingModalProps) {
  const [deleteTableRemapping] = useDeleteTableRemappingMutation();
  const originalTable = (
    <strong key="original" dir="auto">
      {getTableLabel(remapping.from_schema, remapping.from_table_name)}
    </strong>
  );
  const replacementTable = (
    <strong key="replacement" dir="auto">
      {getTableLabel(remapping.to_schema, remapping.to_table_name)}
    </strong>
  );

  const handleSubmit = async () => {
    await deleteTableRemapping(remapping.id).unwrap();
    onClose();
  };

  return (
    <FormProvider initialValues={{}} onSubmit={handleSubmit}>
      <Form>
        <Text>
          {jt`Queries in this worktree will read ${originalTable} again. Questions will fail if that table, or a column they use, doesn’t exist. ${replacementTable} is deleted from the database, with its data. The next run of the transform creates the replacement again.`}
        </Text>
        <Modal.Footer>
          <FormErrorMessage flex={1} />
          <Button onClick={onClose}>{t`Cancel`}</Button>
          <FormSubmitButton
            label={t`Delete remapping`}
            variant="filled"
            color="negative"
          />
        </Modal.Footer>
      </Form>
    </FormProvider>
  );
}
