import { useFormikContext } from "formik";
import { useMemo } from "react";
import { t } from "ttag";
import * as Yup from "yup";

import { FormTextInput } from "metabase/forms";
import { useSearchParams } from "metabase/router";
import * as Errors from "metabase/utils/errors";
import {
  useCreateHttpRequestVariableMutation,
  useDeleteHttpRequestVariableMutation,
  useGetHttpRequestVariableQuery,
  useUpdateHttpRequestVariableMutation,
} from "metabase-enterprise/api";
import type {
  HttpService,
  StoredHttpRequestVariable,
} from "metabase-types/api";

import { getHttpRequestNameSchema, getVariableDefaults } from "../../utils";

import {
  type HttpRequestValueForm,
  HttpRequestValuePage,
} from "./HttpRequestValuePage";
import { RouteServiceGate, useRouteValue } from "./use-route-service";

/** The page of the variable at `:serviceId/variables/:id`, on the tab of the optional `:tab` segment. */
export function HttpRequestVariablePage() {
  const route = useRouteValue(
    useGetHttpRequestVariableQuery,
    t`Variable not found.`,
  );

  if ("element" in route) {
    return route.element;
  }
  return (
    <VariablePage
      key={route.stored.id}
      service={route.service}
      variable={route.stored}
      tab={route.tab}
    />
  );
}

/** The page that creates a variable of the service at `:serviceId`, named after the `name` search parameter. */
export function NewHttpRequestVariablePage() {
  const [searchParams] = useSearchParams();

  return (
    <RouteServiceGate>
      {(service) => (
        <VariablePage
          service={service}
          variable={undefined}
          initialName={searchParams.get("name") ?? ""}
          tab={undefined}
        />
      )}
    </RouteServiceGate>
  );
}

/** A value is required unless the service lists a default for the variable's name, which applies without one. */
const getValidationSchema = (defaults: ReadonlyMap<string, string>) =>
  Yup.object({
    name: getHttpRequestNameSchema(),
    value: Yup.string()
      .default("")
      .when("name", {
        is: (name: string | undefined) =>
          name === undefined || !defaults.has(name),
        then: (schema) => schema.required(Errors.required),
      }),
  });

type HttpRequestVariableValues = Yup.InferType<
  ReturnType<typeof getValidationSchema>
>;

const getValues = (
  variable: StoredHttpRequestVariable | undefined,
  initialName = "",
): HttpRequestVariableValues => ({
  name: variable?.name ?? initialName,
  value: variable?.value ?? "",
});

type VariablePageProps = {
  service: HttpService;
  variable: StoredHttpRequestVariable | undefined;
  initialName?: string;
  tab: string | undefined;
};

/** The page of a variable of a service, which requests read as `{{variables.name}}`, or of a new one. */
function VariablePage({
  service,
  variable,
  initialName,
  tab,
}: VariablePageProps) {
  const [createVariable] = useCreateHttpRequestVariableMutation();
  const [updateVariable] = useUpdateHttpRequestVariableMutation();
  const [deleteVariable] = useDeleteHttpRequestVariableMutation();
  const defaults = useMemo(() => getVariableDefaults(service), [service]);
  const validationSchema = useMemo(
    () => getValidationSchema(defaults),
    [defaults],
  );
  const form: HttpRequestValueForm<
    HttpRequestVariableValues,
    StoredHttpRequestVariable
  > = {
    initialValues: getValues(variable, initialName),
    validationSchema,
    submit: ({ name, value = "" }) =>
      variable === undefined
        ? createVariable({ serviceId: service.id, name, value }).unwrap()
        : updateVariable({
            serviceId: service.id,
            id: variable.id,
            name,
            // without a value, the default its service lists applies
            value: value === "" && defaults.has(name) ? null : value,
          }).unwrap(),
    getValues: (saved) => getValues(saved),
  };

  return (
    <HttpRequestValuePage
      kind="variable"
      service={service}
      stored={variable}
      tabSegment={tab}
      form={form}
      onDelete={(stored) =>
        deleteVariable({ serviceId: service.id, id: stored.id }).unwrap()
      }
    >
      <VariableValueInput defaults={defaults} />
    </HttpRequestValuePage>
  );
}

type VariableValueInputProps = {
  defaults: ReadonlyMap<string, string>;
};

/** The value field, showing the default the service lists for the variable's name. */
function VariableValueInput({ defaults }: VariableValueInputProps) {
  const { values } = useFormikContext<HttpRequestVariableValues>();
  return (
    <FormTextInput
      name="value"
      label={t`Value`}
      description={t`Admins can read it, and a request can send it to any host, so keep credentials in secrets.`}
      placeholder={defaults.get(values.name)}
    />
  );
}
