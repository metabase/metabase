import { t } from "ttag";
import * as Yup from "yup";

import { FormTextInput } from "metabase/forms";
import * as Errors from "metabase/utils/errors";
import {
  useCreateHttpRequestEnvMutation,
  useUpdateHttpRequestEnvMutation,
} from "metabase-enterprise/api";
import type { StoredHttpRequestEnv } from "metabase-types/api";

import { getHttpRequestNameSchema } from "../../utils";
import { HttpRequestValueModal } from "../HttpRequestValueTable";

const VALIDATION_SCHEMA = Yup.object({
  name: getHttpRequestNameSchema(),
  value: Yup.string().required(Errors.required),
});

type HttpRequestEnvValues = Yup.InferType<typeof VALIDATION_SCHEMA>;

type HttpRequestEnvModalProps = {
  /** The variable to edit. Without one, the modal creates a variable. */
  stored?: StoredHttpRequestEnv;
  initialName?: string;
  onClose: () => void;
};

/** Creates or edits a variable of this instance, which requests read as `{{env.name}}`. */
export function HttpRequestEnvModal({
  stored: env,
  initialName = "",
  onClose,
}: HttpRequestEnvModalProps) {
  const [createEnv] = useCreateHttpRequestEnvMutation();
  const [updateEnv] = useUpdateHttpRequestEnvMutation();

  const handleSubmit = ({ name, value }: HttpRequestEnvValues) =>
    env === undefined
      ? createEnv({ name, value }).unwrap()
      : updateEnv({ id: env.id, name, value }).unwrap();

  return (
    <HttpRequestValueModal<HttpRequestEnvValues>
      kind="env"
      isEditing={env !== undefined}
      initialValues={{
        name: env?.name ?? initialName,
        value: env?.value ?? "",
      }}
      validationSchema={VALIDATION_SCHEMA}
      onSubmit={handleSubmit}
      onClose={onClose}
    >
      <FormTextInput
        name="value"
        label={t`Value`}
        description={t`Admins can read it, and a request can send it to any host, so keep credentials in secrets.`}
        data-autofocus
      />
    </HttpRequestValueModal>
  );
}
