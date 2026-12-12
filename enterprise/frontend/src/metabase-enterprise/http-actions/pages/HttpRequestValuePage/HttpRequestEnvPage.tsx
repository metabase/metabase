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
  useCreateHttpRequestEnvMutation,
  useDeleteHttpRequestEnvMutation,
  useGetHttpRequestEnvQuery,
  useUpdateHttpRequestEnvMutation,
} from "metabase-enterprise/api";
import type { HttpService, StoredHttpRequestEnv } from "metabase-types/api";

import { getHttpRequestNameSchema } from "../../utils";

import {
  type HttpRequestValueForm,
  HttpRequestValuePage,
} from "./HttpRequestValuePage";
import { useRouteService } from "./use-route-service";

/** The page of the variable at `:serviceId/variables/:id`, on the tab of the optional `:tab` segment. */
export function HttpRequestEnvPage() {
  const params = useParams<{ id: string; tab?: string }>();
  const envId = Urls.extractEntityId(params.id);
  const service = useRouteService();
  const env = useGetHttpRequestEnvQuery(
    service.serviceId !== undefined && envId !== undefined
      ? { serviceId: service.serviceId, id: envId }
      : skipToken,
  );

  if (service.currentData === undefined || env.currentData === undefined) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper
          loading={service.isFetching || env.isFetching}
          error={
            service.serviceId === undefined || envId === undefined
              ? t`Variable not found.`
              : (service.error ?? env.error)
          }
        />
      </Center>
    );
  }
  return (
    <EnvPage
      key={env.currentData.id}
      service={service.currentData}
      env={env.currentData}
      tab={params.tab}
    />
  );
}

/** The page that creates a variable of the service at `:serviceId`, named after the `name` search parameter. */
export function NewHttpRequestEnvPage() {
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
    <EnvPage
      service={service}
      env={undefined}
      initialName={searchParams.get("name") ?? ""}
      tab={undefined}
    />
  );
}

const getValidationSchema = () =>
  Yup.object({
    name: getHttpRequestNameSchema(),
    value: Yup.string().required(Errors.required),
  });

type HttpRequestEnvValues = Yup.InferType<
  ReturnType<typeof getValidationSchema>
>;

const getValues = (
  env: StoredHttpRequestEnv | undefined,
  initialName = "",
): HttpRequestEnvValues => ({
  name: env?.name ?? initialName,
  value: env?.value ?? "",
});

type EnvPageProps = {
  service: HttpService;
  env: StoredHttpRequestEnv | undefined;
  initialName?: string;
  tab: string | undefined;
};

/** The page of a variable of a service, which requests read as `{{env.name}}`, or of a new one. */
function EnvPage({ service, env, initialName, tab }: EnvPageProps) {
  const [createEnv] = useCreateHttpRequestEnvMutation();
  const [updateEnv] = useUpdateHttpRequestEnvMutation();
  const [deleteEnv] = useDeleteHttpRequestEnvMutation();
  const validationSchema = useMemo(getValidationSchema, []);
  const form: HttpRequestValueForm<HttpRequestEnvValues, StoredHttpRequestEnv> =
    {
      initialValues: getValues(env, initialName),
      validationSchema,
      submit: ({ name, value }) =>
        env === undefined
          ? createEnv({ serviceId: service.id, name, value }).unwrap()
          : updateEnv({
              serviceId: service.id,
              id: env.id,
              name,
              value,
            }).unwrap(),
      getValues: (saved) => getValues(saved),
    };

  return (
    <HttpRequestValuePage
      kind="env"
      service={service}
      stored={env}
      tabSegment={tab}
      form={form}
      onDelete={(stored) =>
        deleteEnv({ serviceId: service.id, id: stored.id }).unwrap()
      }
    >
      <FormTextInput
        name="value"
        label={t`Value`}
        description={t`Admins can read it, and a request can send it to any host, so keep credentials in secrets.`}
      />
    </HttpRequestValuePage>
  );
}
