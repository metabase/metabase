import { t } from "ttag";

import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
} from "metabase/forms";
import { Button, FocusTrap, Modal, Text } from "metabase/ui";
import { useDeleteTableRemappingMutation } from "metabase-enterprise/api";
import type { TableRemapping } from "metabase-types/api";

import { getTableLabel } from "../utils";

type DeleteTableRemappingModalProps = {
  remapping: TableRemapping;
  onClose: () => void;
};

export function DeleteTableRemappingModal({
  remapping,
  onClose,
}: DeleteTableRemappingModalProps) {
  const [deleteTableRemapping] = useDeleteTableRemappingMutation();
  const originalTable = getTableLabel(
    remapping.from_schema,
    remapping.from_table_name,
  );
  const replacementTable = getTableLabel(
    remapping.to_schema,
    remapping.to_table_name,
  );

  const handleSubmit = async () => {
    await deleteTableRemapping(remapping.id).unwrap();
    onClose();
  };

  return (
    <Modal title={t`Delete this table remapping?`} opened onClose={onClose}>
      <FocusTrap.InitialFocus />
      <FormProvider initialValues={{}} onSubmit={handleSubmit}>
        <Form>
          <Text>
            {t`Queries will read ${originalTable} again. This doesn’t delete ${replacementTable}.`}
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
    </Modal>
  );
}
