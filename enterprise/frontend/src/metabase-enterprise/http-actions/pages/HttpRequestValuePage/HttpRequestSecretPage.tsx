import { useMemo } from "react";
import { t } from "ttag";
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

const getValidationSchema = (hasValue: boolean) => {
  // trimmed only to validate, so that a blank value is refused; the value is saved as typed
  const valueSchema = Yup.string().trim().default("");
  return Yup.object({
    name: getHttpRequestNameSchema(),
    value: hasValue ? valueSchema : valueSchema.required(Errors.required),
    allowed_hosts: Yup.string()
      .defined()
      .test(
        "has-host",
        Errors.required,
        (value) => value !== undefined && parseOrigins(value).length > 0,
      ),
  });
};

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
  allowed_hosts: (secret?.allowed_hosts ?? initialAllowedHosts).join("\n"),
});

type SecretPageProps = {
  service: HttpService;
  secret: StoredHttpRequestSecret | undefined;
  initialName?: string;
  tab: string | undefined;
};

/**
 * The page of a secret of a service, or of a new one, which starts from the origins its service lists for its name.
 * The value is write-only: editing never shows it, and an empty value keeps it.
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
  const hasValue = secret !== undefined;
  const validationSchema = useMemo(
    () => getValidationSchema(hasValue),
    [hasValue],
  );
  const initialAllowedHosts = service.secrets?.find(
    (detail) => detail.name === initialName,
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
      <SecretFields hasValue={hasValue} />
    </HttpRequestValuePage>
  );
}

type SecretFieldsProps = {
  hasValue: boolean;
};

/** The fields of a secret under its name: its write-only value and its allowed origins. */
function SecretFields({ hasValue }: SecretFieldsProps) {
  return (
    <>
      <FormTextInput
        name="value"
        type="password"
        autoComplete="new-password"
        label={t`Value`}
        description={
          hasValue
            ? t`The current value can't be shown. Type a new one to replace it.`
            : t`Saved as is. Nobody can see it again, not even you.`
        }
        placeholder={
          hasValue ? t`Leave empty to keep the current value` : undefined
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
