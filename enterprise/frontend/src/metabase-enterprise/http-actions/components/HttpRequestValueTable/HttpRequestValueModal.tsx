import type { ReactNode } from "react";
import { t } from "ttag";

import { useMetadataToasts } from "metabase/common/hooks";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
  FormTextInput,
  type ValidationSchema,
} from "metabase/forms";
import { Button, Modal, Stack } from "metabase/ui";

import { type HttpRequestValueKind, getHttpRequestValueCopy } from "./utils";

type HttpRequestValueModalProps<Values extends { name: string }> = {
  kind: HttpRequestValueKind;
  isEditing: boolean;
  initialValues: Values;
  validationSchema: ValidationSchema<Values>;
  /** Saves the value. A rejection keeps the modal open with its error. */
  onSubmit: (values: Values) => Promise<unknown>;
  onClose: () => void;
  /** The fields under the name. */
  children: ReactNode;
};

/** Creates or edits a secret or a variable: its name, the fields its kind adds, and a toast once it's saved. */
export function HttpRequestValueModal<Values extends { name: string }>({
  kind,
  isEditing,
  initialValues,
  validationSchema,
  onSubmit,
  onClose,
  children,
}: HttpRequestValueModalProps<Values>) {
  const copy = getHttpRequestValueCopy(kind);
  const { sendSuccessToast } = useMetadataToasts();

  const handleSubmit = async (values: Values) => {
    await onSubmit(values);
    sendSuccessToast(isEditing ? copy.updated : copy.created);
    onClose();
  };

  return (
    <Modal
      title={isEditing ? copy.editTitle : copy.createTitle}
      opened
      onClose={onClose}
    >
      <FormProvider
        initialValues={initialValues}
        validationSchema={validationSchema}
        onSubmit={handleSubmit}
      >
        <Form>
          <Stack gap="lg" mt="sm">
            <FormTextInput
              name="name"
              label={t`Name`}
              description={
                isEditing
                  ? t`Renaming it breaks the actions that use the old name.`
                  : copy.usage
              }
            />
            {children}
          </Stack>
          <Modal.Footer>
            <FormErrorMessage flex={1} />
            <Button onClick={onClose}>{t`Cancel`}</Button>
            <FormSubmitButton
              label={isEditing ? t`Save` : t`Create`}
              variant="filled"
            />
          </Modal.Footer>
        </Form>
      </FormProvider>
    </Modal>
  );
}
