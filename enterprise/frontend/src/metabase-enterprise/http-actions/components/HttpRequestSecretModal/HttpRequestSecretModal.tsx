import { useFormikContext } from "formik";
import { useMemo } from "react";
import { t } from "ttag";
import _ from "underscore";
import * as Yup from "yup";

import { FormTextInput, FormTextarea } from "metabase/forms";
import * as Errors from "metabase/utils/errors";
import {
  useCreateHttpRequestSecretMutation,
  useUpdateHttpRequestSecretMutation,
} from "metabase-enterprise/api";
import type { StoredHttpRequestSecret } from "metabase-types/api";

import { getHttpRequestNameSchema, parseOrigins } from "../../utils";
import { HttpRequestValueModal } from "../HttpRequestValueTable";

/**
 * Whether saving `allowedHostsText` as the origins of a secret that has `storedAllowedHosts`, none for a new one, needs
 * its value. The backend compares origins ignoring case and order. The text is undefined once the field is emptied.
 */
function isValueRequired(
  storedAllowedHosts: string[] | undefined,
  allowedHostsText: string | undefined,
) {
  if (storedAllowedHosts === undefined) {
    return true;
  }
  const normalize = (origins: string[]) =>
    _.uniq(origins.map((origin) => origin.toLowerCase())).sort();
  return !_.isEqual(
    normalize(storedAllowedHosts),
    normalize(parseOrigins(allowedHostsText ?? "")),
  );
}

const getValidationSchema = (storedAllowedHosts: string[] | undefined) =>
  Yup.object({
    name: getHttpRequestNameSchema(),
    // trimmed only to validate, so that a blank value is refused; the value is saved as typed
    value: Yup.string()
      .trim()
      .default("")
      .when("allowed_hosts", {
        is: (allowedHostsText: string | undefined) =>
          isValueRequired(storedAllowedHosts, allowedHostsText),
        then: (schema) => schema.required(Errors.required),
      }),
    allowed_hosts: Yup.string()
      .defined()
      .test(
        "has-host",
        Errors.required,
        (value) => value !== undefined && parseOrigins(value).length > 0,
      ),
  });

type HttpRequestSecretValues = Yup.InferType<
  ReturnType<typeof getValidationSchema>
>;

type HttpRequestSecretModalProps = {
  /** The secret to edit. Without one, the modal creates a secret. */
  stored?: StoredHttpRequestSecret;
  initialName?: string;
  initialAllowedHosts?: string[];
  onCreate?: (secret: StoredHttpRequestSecret) => void;
  onClose: () => void;
};

/**
 * Creates a secret of this instance, starting from a name and allowed origins, such as a template slot's, or edits one.
 * The value is write-only: editing never shows it, and an empty value keeps it unless the origins change.
 */
export function HttpRequestSecretModal({
  stored: secret,
  initialName = "",
  initialAllowedHosts = [],
  onCreate,
  onClose,
}: HttpRequestSecretModalProps) {
  const [createSecret] = useCreateHttpRequestSecretMutation();
  const [updateSecret] = useUpdateHttpRequestSecretMutation();
  const storedAllowedHosts = secret?.allowed_hosts;
  const validationSchema = useMemo(
    () => getValidationSchema(storedAllowedHosts),
    [storedAllowedHosts],
  );

  const handleSubmit = async ({
    name,
    value,
    allowed_hosts,
  }: HttpRequestSecretValues) => {
    const allowedHosts = parseOrigins(allowed_hosts);
    if (secret === undefined) {
      const created = await createSecret({
        name,
        value,
        allowed_hosts: allowedHosts,
      }).unwrap();
      onCreate?.(created);
    } else {
      await updateSecret({
        id: secret.id,
        name,
        allowed_hosts: allowedHosts,
        // an emptied field is undefined, and a blank value would keep the stored one anyway
        ...(value !== undefined && value.trim() !== "" ? { value } : {}),
      }).unwrap();
    }
  };

  return (
    <HttpRequestValueModal<HttpRequestSecretValues>
      kind="secret"
      isEditing={secret !== undefined}
      initialValues={{
        name: secret?.name ?? initialName,
        value: "",
        allowed_hosts: (storedAllowedHosts ?? initialAllowedHosts).join("\n"),
      }}
      validationSchema={validationSchema}
      onSubmit={handleSubmit}
      onClose={onClose}
    >
      <SecretValueInput storedAllowedHosts={storedAllowedHosts} />
      <FormTextarea
        name="allowed_hosts"
        label={t`Allowed origins`}
        description={t`One per line, such as https://api.example.com. The secret is only sent to these origins.`}
        minRows={3}
      />
    </HttpRequestValueModal>
  );
}

type SecretValueInputProps = {
  storedAllowedHosts: string[] | undefined;
};

function SecretValueInput({ storedAllowedHosts }: SecretValueInputProps) {
  const { values } = useFormikContext<HttpRequestSecretValues>();
  const isNew = storedAllowedHosts === undefined;
  const isRequired = isValueRequired(storedAllowedHosts, values.allowed_hosts);

  return (
    <FormTextInput
      name="value"
      type="password"
      autoComplete="new-password"
      label={t`Value`}
      description={getValueDescription(isNew, isRequired)}
      placeholder={
        isRequired ? undefined : t`Leave empty to keep the current value`
      }
      data-autofocus
    />
  );
}

function getValueDescription(isNew: boolean, isRequired: boolean) {
  if (isNew) {
    return t`Saved as is. Nobody can see it again, not even you.`;
  }
  return isRequired
    ? t`Changing the allowed origins needs the value again, so that nobody who doesn't know it can send it to another origin.`
    : t`The current value can't be shown. Type a new one to replace it.`;
}
