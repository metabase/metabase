import { useMemo } from "react";
import { t } from "ttag";
import * as Yup from "yup";

import { useMetadataToasts } from "metabase/common/hooks";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
  FormTextInput,
} from "metabase/forms";
import { Button, Modal, Stack } from "metabase/ui";
import * as Errors from "metabase/utils/errors";
import {
  useCreateHttpRequestEnvMutation,
  useUpdateHttpRequestEnvMutation,
} from "metabase-enterprise/api";
import type { StoredHttpRequestEnv } from "metabase-types/api";

import { getHttpRequestNameSchema } from "../../utils";

const getValidationSchema = () =>
  Yup.object({
    name: getHttpRequestNameSchema(),
    value: Yup.string().required(Errors.required),
  });

type HttpRequestEnvValues = Yup.InferType<
  ReturnType<typeof getValidationSchema>
>;

type HttpRequestEnvModalProps = {
  /** The variable to edit. Without one, the modal creates a variable. */
  env?: StoredHttpRequestEnv;
  initialName?: string;
  onClose: () => void;
};

/** Creates or edits a variable of this instance, which requests read as `{{env.name}}`. */
export function HttpRequestEnvModal({
  env,
  initialName = "",
  onClose,
}: HttpRequestEnvModalProps) {
  const [createEnv] = useCreateHttpRequestEnvMutation();
  const [updateEnv] = useUpdateHttpRequestEnvMutation();
  const { sendSuccessToast } = useMetadataToasts();
  const validationSchema = useMemo(getValidationSchema, []);
  const initialValues: HttpRequestEnvValues = {
    name: env?.name ?? initialName,
    value: env?.value ?? "",
  };

  const handleSubmit = async ({ name, value }: HttpRequestEnvValues) => {
    if (env === undefined) {
      await createEnv({ name, value }).unwrap();
      sendSuccessToast(t`Variable created`);
    } else {
      await updateEnv({ id: env.id, name, value }).unwrap();
      sendSuccessToast(t`Variable updated`);
    }
    onClose();
  };

  return (
    <Modal
      title={env === undefined ? t`Create variable` : t`Edit variable`}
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
                env === undefined
                  ? t`Use it in a request as {{env.name}}.`
                  : t`Renaming it breaks the actions that use the old name.`
              }
            />
            <FormTextInput
              name="value"
              label={t`Value`}
              description={t`Admins can read it, and a request can send it to any host, so keep credentials in secrets.`}
              data-autofocus
            />
          </Stack>
          <Modal.Footer>
            <FormErrorMessage flex={1} />
            <Button onClick={onClose}>{t`Cancel`}</Button>
            <FormSubmitButton
              label={env === undefined ? t`Create` : t`Save`}
              variant="filled"
            />
          </Modal.Footer>
        </Form>
      </FormProvider>
    </Modal>
  );
}
