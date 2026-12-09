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
import type {
  HttpServiceId,
  StoredHttpRequestSecret,
} from "metabase-types/api";

import { getHttpRequestNameSchema, parseOrigins } from "../../utils";

/** The allowed origins of `secret` when it's set; undefined for a new one or one that isn't set, which has no value. */
export function getSetAllowedHosts(
  secret: StoredHttpRequestSecret | undefined,
): string[] | undefined {
  return secret?.set ? secret.allowed_hosts : undefined;
}

/**
 * Whether saving `allowedHostsText` as the origins of a secret that has `storedAllowedHosts`, none for one without a
 * value, needs its value. The backend compares origins ignoring case and order. The text is undefined once the field is emptied.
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

const getValues = (
  secret: StoredHttpRequestSecret | undefined,
  initialName = "",
  initialAllowedHosts: string[] = [],
): HttpRequestSecretValues => ({
  name: secret?.name ?? initialName,
  value: "",
  allowed_hosts: (getSetAllowedHosts(secret) ?? initialAllowedHosts).join("\n"),
});

type HttpRequestSecretFormOpts = {
  serviceId: HttpServiceId;
  /** The secret to edit, set or not. Without one, the form creates a secret of the service. */
  secret?: StoredHttpRequestSecret;
  initialName?: string;
  /** The origins the form starts with for a secret that has no value. */
  initialAllowedHosts?: string[];
};

/**
 * The form of a secret of a service, starting from a name and allowed origins, such as the service lists for it, or from
 * the set secret it edits: its initial values, its validation, `submit`, which creates or updates it and resolves to it as
 * stored, and `getValues`, which gives what a saved secret shows. The value is write-only: editing never shows it, and
 * an empty value keeps it unless the origins change.
 */
export function useHttpRequestSecretForm({
  serviceId,
  secret,
  initialName,
  initialAllowedHosts,
}: HttpRequestSecretFormOpts) {
  const [createSecret] = useCreateHttpRequestSecretMutation();
  const [updateSecret] = useUpdateHttpRequestSecretMutation();
  const storedAllowedHosts = getSetAllowedHosts(secret);
  const validationSchema = useMemo(
    () => getValidationSchema(storedAllowedHosts),
    [storedAllowedHosts],
  );

  const submit = ({
    name,
    value,
    allowed_hosts,
  }: HttpRequestSecretValues): Promise<StoredHttpRequestSecret> => {
    const allowedHosts = parseOrigins(allowed_hosts);
    return secret === undefined
      ? createSecret({
          serviceId,
          name,
          value,
          allowed_hosts: allowedHosts,
        }).unwrap()
      : updateSecret({
          serviceId,
          id: secret.id,
          name,
          allowed_hosts: allowedHosts,
          // an emptied field is undefined, and a blank value would keep the stored one anyway
          ...(value !== undefined && value.trim() !== "" ? { value } : {}),
        }).unwrap();
  };

  return {
    initialValues: getValues(secret, initialName, initialAllowedHosts),
    validationSchema,
    submit,
    getValues: (saved: StoredHttpRequestSecret) => getValues(saved),
  };
}

type HttpRequestSecretFieldsProps = {
  /** The allowed origins of the set secret being edited, none for one without a value. */
  storedAllowedHosts: string[] | undefined;
};

/** The fields of a secret under its name: its write-only value and its allowed origins. */
export function HttpRequestSecretFields({
  storedAllowedHosts,
}: HttpRequestSecretFieldsProps) {
  return (
    <>
      <SecretValueInput storedAllowedHosts={storedAllowedHosts} />
      <FormTextarea
        name="allowed_hosts"
        label={t`Allowed origins`}
        description={t`One per line, such as https://api.example.com. The secret is only sent to these origins.`}
        minRows={3}
      />
    </>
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
