import { useMemo } from "react";
import { t } from "ttag";
import * as Yup from "yup";

import { useCreateHttpRequestSecretMutation } from "metabase/api";
import { useMetadataToasts } from "metabase/common/hooks";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
  FormTextInput,
  FormTextarea,
} from "metabase/forms";
import { Button, Modal, Stack } from "metabase/ui";
import * as Errors from "metabase/utils/errors";
import type { StoredHttpRequestSecret } from "metabase-types/api";

import { isIdentifier } from "../../utils";

function getAllowedHosts(text: string): string[] {
  return text
    .split("\n")
    .map((host) => host.trim())
    .filter((host) => host !== "");
}

const getValidationSchema = () =>
  Yup.object({
    name: Yup.string()
      .required(Errors.required)
      .test(
        "is-identifier",
        () =>
          t`A name starts with a letter and holds only letters, digits and underscores.`,
        (value) => value === undefined || isIdentifier(value),
      ),
    value: Yup.string().required(Errors.required),
    allowed_hosts: Yup.string()
      .defined()
      .test(
        "has-host",
        Errors.required,
        (value) => value !== undefined && getAllowedHosts(value).length > 0,
      ),
  });

type HttpRequestSecretValues = Yup.InferType<
  ReturnType<typeof getValidationSchema>
>;

type HttpRequestSecretModalProps = {
  initialName: string;
  initialAllowedHosts: string[];
  onCreate?: (secret: StoredHttpRequestSecret) => void;
  onClose: () => void;
};

/** Creates a secret of this instance, starting from a name and allowed origins, such as a template slot's. */
export function HttpRequestSecretModal({
  initialName,
  initialAllowedHosts,
  onCreate,
  onClose,
}: HttpRequestSecretModalProps) {
  const [createSecret] = useCreateHttpRequestSecretMutation();
  const { sendSuccessToast } = useMetadataToasts();
  const validationSchema = useMemo(getValidationSchema, []);
  const initialValues: HttpRequestSecretValues = {
    name: initialName,
    value: "",
    allowed_hosts: initialAllowedHosts.join("\n"),
  };

  const handleSubmit = async ({
    name,
    value,
    allowed_hosts,
  }: HttpRequestSecretValues) => {
    const secret = await createSecret({
      name,
      value,
      allowed_hosts: getAllowedHosts(allowed_hosts),
    }).unwrap();
    sendSuccessToast(t`Secret created`);
    onCreate?.(secret);
    onClose();
  };

  return (
    <Modal title={t`Create secret`} opened onClose={onClose}>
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
              description={t`Use it in a request as {{secrets.name}}.`}
            />
            <FormTextInput
              name="value"
              type="password"
              autoComplete="new-password"
              label={t`Value`}
              description={t`Saved as is. Nobody can see it again, not even you.`}
              data-autofocus
            />
            <FormTextarea
              name="allowed_hosts"
              label={t`Allowed origins`}
              description={t`One per line, such as https://api.example.com. The secret is only sent to these origins.`}
              minRows={3}
            />
          </Stack>
          <Modal.Footer>
            <FormErrorMessage flex={1} />
            <Button onClick={onClose}>{t`Cancel`}</Button>
            <FormSubmitButton label={t`Create`} variant="filled" />
          </Modal.Footer>
        </Form>
      </FormProvider>
    </Modal>
  );
}
