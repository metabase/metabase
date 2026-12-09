import { useFormikContext } from "formik";
import { useMemo } from "react";
import { t } from "ttag";
import * as Yup from "yup";

import { skipToken } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { FormTextInput } from "metabase/forms";
import { useParams, useSearchParams } from "metabase/router";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";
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
import { useRouteService } from "./use-route-service";

/** The page of the variable at `:serviceId/variables/:id`, on the tab of the optional `:tab` segment. */
export function HttpRequestVariablePage() {
  const params = useParams<{ id: string; tab?: string }>();
  const variableId = Urls.extractEntityId(params.id);
  const service = useRouteService();
  const variable = useGetHttpRequestVariableQuery(
    service.serviceId !== undefined && variableId !== undefined
      ? { serviceId: service.serviceId, id: variableId }
      : skipToken,
  );

  if (service.currentData === undefined || variable.currentData === undefined) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper
          loading={service.isFetching || variable.isFetching}
          error={
            service.serviceId === undefined || variableId === undefined
              ? t`Variable not found.`
              : (service.error ?? variable.error)
          }
        />
      </Center>
    );
  }
  return (
    <VariablePage
      key={variable.currentData.id}
      service={service.currentData}
      variable={variable.currentData}
      tab={params.tab}
    />
  );
}

/** The page that creates a variable of the service at `:serviceId`, named after the `name` search parameter. */
export function NewHttpRequestVariablePage() {
  const [searchParams] = useSearchParams();
  const { currentData: service, isFetching, error } = useRouteService();

  if (service === undefined) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isFetching} error={error} />
      </Center>
    );
  }
  return (
    <VariablePage
      service={service}
      variable={undefined}
      initialName={searchParams.get("name") ?? ""}
      tab={undefined}
    />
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
