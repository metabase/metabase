import { useFormikContext } from "formik";
import { useMemo } from "react";
import { t } from "ttag";
import _ from "underscore";
import * as Yup from "yup";

import { FormTextInput, FormTextarea } from "metabase/forms";
import { useSearchParams } from "metabase/router";
import * as Errors from "metabase/utils/errors";
import {
  useCreateHttpRequestSecretMutation,
  useDeleteHttpRequestSecretMutation,
  useGetHttpRequestSecretQuery,
  useUpdateHttpRequestSecretMutation,
} from "metabase-enterprise/api";
import type { HttpService, StoredHttpRequestSecret } from "metabase-types/api";

import { getHttpRequestNameSchema, parseOrigins } from "../../utils";

import {
  type HttpRequestValueForm,
  HttpRequestValuePage,
} from "./HttpRequestValuePage";
import { RouteServiceGate, useRouteValue } from "./use-route-service";

/** The page of the secret at `:serviceId/secrets/:id`, on the tab of the optional `:tab` segment. */
export function HttpRequestSecretPage() {
  const route = useRouteValue(
    useGetHttpRequestSecretQuery,
    t`Secret not found.`,
  );

  if ("element" in route) {
    return route.element;
  }
  return (
    <SecretPage
      key={route.stored.id}
      service={route.service}
      secret={route.stored}
      tab={route.tab}
    />
  );
}

/**
 * The page that creates a secret of the service at `:serviceId`, named after the `name` search parameter when there is
 * one, with the allowed origins the service lists for that name.
 */
export function NewHttpRequestSecretPage() {
  const [searchParams] = useSearchParams();

  return (
    <RouteServiceGate>
      {(service) => (
        <SecretPage
          service={service}
          secret={undefined}
          initialName={searchParams.get("name") ?? ""}
          tab={undefined}
        />
      )}
    </RouteServiceGate>
  );
}

/** The allowed origins of `secret` when it's set; undefined for a new one or one that isn't set, which has no value. */
function getSetAllowedHosts(
  secret: StoredHttpRequestSecret | undefined,
): string[] | undefined {
  return secret?.set ? secret.allowed_hosts : undefined;
}

/**
 * Whether saving `allowedHostsText` as the origins of a secret that has `storedAllowedHosts`, none for one without a
 * value, needs its value. The backend compares origins ignoring case and order. The text is undefined once the field
 * is emptied.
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

type SecretPageProps = {
  service: HttpService;
  secret: StoredHttpRequestSecret | undefined;
  initialName?: string;
  tab: string | undefined;
};

/**
 * The page of a secret of a service, or of a new one, which starts from the origins its service lists for its name.
 * The value is write-only: editing never shows it, and an empty value keeps it unless the origins change.
 */
function SecretPage({
  service,
  secret,
  initialName = "",
  tab,
}: SecretPageProps) {
  const [createSecret] = useCreateHttpRequestSecretMutation();
  const [updateSecret] = useUpdateHttpRequestSecretMutation();
  const [deleteSecret] = useDeleteHttpRequestSecretMutation();
  const storedAllowedHosts = getSetAllowedHosts(secret);
  const validationSchema = useMemo(
    () => getValidationSchema(storedAllowedHosts),
    [storedAllowedHosts],
  );
  const initialAllowedHosts = service.secrets?.find(
    (detail) => detail.name === (secret?.name ?? initialName),
  )?.allowed_hosts;
  const form: HttpRequestValueForm<
    HttpRequestSecretValues,
    StoredHttpRequestSecret
  > = {
    initialValues: getValues(secret, initialName, initialAllowedHosts),
    validationSchema,
    submit: ({ name, value, allowed_hosts }) => {
      const allowedHosts = parseOrigins(allowed_hosts);
      return secret === undefined
        ? createSecret({
            serviceId: service.id,
            name,
            value,
            allowed_hosts: allowedHosts,
          }).unwrap()
        : updateSecret({
            serviceId: service.id,
            id: secret.id,
            name,
            allowed_hosts: allowedHosts,
            // an emptied field is undefined, and a blank value would keep the stored one anyway
            ...(value !== undefined && value.trim() !== "" ? { value } : {}),
          }).unwrap();
    },
    getValues: (saved) => getValues(saved),
  };

  return (
    <HttpRequestValuePage
      kind="secret"
      service={service}
      stored={secret}
      tabSegment={tab}
      form={form}
      onDelete={(stored) =>
        deleteSecret({ serviceId: service.id, id: stored.id }).unwrap()
      }
    >
      <SecretFields storedAllowedHosts={storedAllowedHosts} />
    </HttpRequestValuePage>
  );
}

type SecretFieldsProps = {
  /** The allowed origins of the set secret being edited, none for one without a value. */
  storedAllowedHosts: string[] | undefined;
};

/** The fields of a secret under its name: its write-only value and its allowed origins. */
function SecretFields({ storedAllowedHosts }: SecretFieldsProps) {
  const { values } = useFormikContext<HttpRequestSecretValues>();
  const hasNoValue = storedAllowedHosts === undefined;
  const isRequired = isValueRequired(storedAllowedHosts, values.allowed_hosts);

  return (
    <>
      <FormTextInput
        name="value"
        type="password"
        autoComplete="new-password"
        label={t`Value`}
        description={getValueDescription(hasNoValue, isRequired)}
        placeholder={
          isRequired ? undefined : t`Leave empty to keep the current value`
        }
        data-autofocus
      />
      <FormTextarea
        name="allowed_hosts"
        label={t`Allowed origins`}
        description={t`One per line, such as https://api.example.com. The secret is only sent to these origins.`}
        minRows={3}
      />
    </>
  );
}

function getValueDescription(hasNoValue: boolean, isRequired: boolean) {
  if (hasNoValue) {
    return t`Saved as is. Nobody can see it again, not even you.`;
  }
  return isRequired
    ? t`Changing the allowed origins needs the value again, so that nobody who doesn't know it can send it to another origin.`
    : t`The current value can't be shown. Type a new one to replace it.`;
}
