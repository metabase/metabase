import { jt, t } from "ttag";

import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
} from "metabase/forms";
import { Button, FocusTrap, Modal, Text } from "metabase/ui";
import { useDeleteTransformTableRemappingMutation } from "metabase-enterprise/api";
import type { TransformTableRemapping } from "metabase-types/api";

import { getTableLabel } from "../utils";

type DeleteTransformTableRemappingModalProps = {
  remapping: TransformTableRemapping;
  onClose: () => void;
};

export function DeleteTransformTableRemappingModal({
  remapping,
  onClose,
}: DeleteTransformTableRemappingModalProps) {
  const [deleteTransformTableRemapping] =
    useDeleteTransformTableRemappingMutation();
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
    await deleteTransformTableRemapping(remapping.id).unwrap();
    onClose();
  };

  return (
    <Modal title={t`Delete this table remapping?`} opened onClose={onClose}>
      <FocusTrap.InitialFocus />
      <FormProvider initialValues={{}} onSubmit={handleSubmit}>
        <Form>
          <Text>
            {jt`Queries will read ${originalTable}, and fail if it doesn’t exist. ${replacementTable} isn’t deleted. While table remapping is on, the next run of the transform creates the remapping again.`}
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
