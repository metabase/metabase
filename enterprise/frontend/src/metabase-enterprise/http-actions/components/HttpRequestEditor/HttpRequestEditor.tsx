import { useFormikContext } from "formik";
import { useMemo } from "react";
import { t } from "ttag";
import _ from "underscore";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Group, Select, Stack } from "metabase/ui";
import {
  useListHttpRequestEnvsQuery,
  useListHttpRequestSecretsQuery,
} from "metabase-enterprise/api";
import type {
  HttpRequestEnv,
  HttpRequestMethod,
  HttpRequestSecret,
} from "metabase-types/api";

import {
  DEFAULT_TIMEOUT_MS,
  type HttpRequestFormValues,
  MAX_TIMEOUT_MS,
  getParameterItems,
  scanRequestPlaceholders,
  setMethod,
} from "../../hooks/use-http-request-form";
import { NUMBER_INPUT_WIDTH, getPlaceholderOptions } from "../../utils";
import {
  ErrorList,
  NumberField,
  SwitchField,
  useFormReadOnly,
} from "../HttpActionForm";
import { getSetNames } from "../HttpRequestValueTable";
import { IdentityTrustAlert } from "../IdentityTrustAlert";

import { DeclaredNamesSection } from "./DeclaredNamesSection";
import { HttpRequestBodyEditor } from "./HttpRequestBodyEditor";
import { AddEntryButton, HttpRequestEntryList } from "./HttpRequestEntryList";
import { PlaceholderField } from "./PlaceholderInput";

const REQUEST_KEY = "http_action.request";
const QUERY_KEY = `${REQUEST_KEY}.query`;
const HEADERS_KEY = `${REQUEST_KEY}.headers`;

const HTTP_REQUEST_METHODS: HttpRequestMethod[] = [
  "GET",
  "POST",
  "PUT",
  "PATCH",
  "DELETE",
];

type HttpRequestEditorProps = {
  /** What each env value falls back to while it isn't set, by name, such as a template's API root. */
  envDefaults?: Readonly<Record<string, string>>;
};

/** The request of the `http_action` of the form it's in, with the secrets and variables it declares. */
export function HttpRequestEditor({ envDefaults }: HttpRequestEditorProps) {
  const { values, setFieldValue } = useFormikContext<HttpRequestFormValues>();
  const { request, secrets, env } = values.http_action;
  const readOnly = useFormReadOnly();
  const { data: secretList } = useListHttpRequestSecretsQuery();
  const { data: envList } = useListHttpRequestEnvsQuery();
  const usedNames = useMemo(() => scanRequestPlaceholders(request), [request]);
  const parameterSlugs = useMemo(
    () => getParameterItems(values).map(({ parameter }) => parameter.slug),
    [values],
  );
  const placeholderOptions = useMemo(
    () =>
      getPlaceholderOptions({
        params: parameterSlugs,
        secrets: _.uniq([...(secrets ?? []), ...getNames(secretList)]),
        env: _.uniq([...(env ?? []), ...getNames(envList)]),
      }),
    [parameterSlugs, secrets, env, secretList, envList],
  );

  return (
    <Stack gap="2.5rem" data-testid="http-request-editor">
      <TitleSection
        withCard={false}
        asRegion
        label={t`Request`}
        description={t`Sent from the server, not the browser. The scheme and host must be literal or come from a variable.`}
      >
        <Group gap="sm" wrap="nowrap" align="flex-start">
          <Select
            w="8rem"
            data={HTTP_REQUEST_METHODS}
            value={request.method}
            disabled={readOnly}
            allowDeselect={false}
            aria-label={t`Method`}
            onChange={(method) =>
              setFieldValue(REQUEST_KEY, setMethod(request, method))
            }
          />
          <PlaceholderField
            name={`${REQUEST_KEY}.url`}
            flex={1}
            placeholder="https://crm.example.com/deals/{{params.deal_id}}"
            placeholderOptions={placeholderOptions}
            aria-label={t`URL`}
          />
        </Group>
        <ErrorList prefix={`${REQUEST_KEY}.method`} />
      </TitleSection>
      <TitleSection
        withCard={false}
        asRegion
        label={t`Query parameters`}
        actions={
          !readOnly && (
            <AddEntryButton name={QUERY_KEY} label={t`Add query parameter`} />
          )
        }
      >
        <HttpRequestEntryList
          name={QUERY_KEY}
          nameLabel={t`Query parameter name`}
          valueLabel={t`Query parameter value`}
          namePlaceholder="page"
          valuePlaceholder="{{params.page}}"
          emptyMessage={t`No query parameters`}
          placeholderOptions={placeholderOptions}
        />
      </TitleSection>
      <TitleSection
        withCard={false}
        asRegion
        label={t`Headers`}
        actions={
          !readOnly && (
            <AddEntryButton name={HEADERS_KEY} label={t`Add header`} />
          )
        }
      >
        <HttpRequestEntryList
          name={HEADERS_KEY}
          nameLabel={t`Header name`}
          valueLabel={t`Header value`}
          namePlaceholder="Authorization"
          valuePlaceholder="Bearer {{secrets.api_token}}"
          emptyMessage={t`No headers`}
          placeholderOptions={placeholderOptions}
        />
      </TitleSection>
      <HttpRequestBodyEditor
        request={request}
        placeholderOptions={placeholderOptions}
      />
      <TitleSection
        withCard={false}
        asRegion
        label={t`Timeout`}
        description={t`How long to wait for the response, in milliseconds, up to 30,000.`}
      >
        <NumberField
          name={`${REQUEST_KEY}.timeout_ms`}
          maw={NUMBER_INPUT_WIDTH}
          placeholder={String(DEFAULT_TIMEOUT_MS)}
          min={1}
          max={MAX_TIMEOUT_MS}
          clampBehavior="strict"
          allowDecimal={false}
          aria-label={t`Timeout`}
        />
      </TitleSection>
      <TitleSection label={t`Identity`} withCard={false} asRegion>
        <SwitchField
          name={`${REQUEST_KEY}.sign_identity`}
          label={t`Send the user's identity`}
          // eslint-disable-next-line metabase/no-literal-metabase-strings -- HTTP header name
          description={t`Adds an X-Metabase-Identity header: a token that says who the user is, signed with the JWT SSO secret, which the service checks with the same secret.`}
        />
        <IdentityTrustAlert />
      </TitleSection>
      <DeclaredNamesSection
        name="http_action.secrets"
        label={t`Secrets`}
        description={t`The secrets the request uses, as {{secrets.name}}. Their values are set on this instance, on the Secrets tab.`}
        addLabel={t`Add a secret`}
        emptyMessage={t`No secrets`}
        usedNames={usedNames.secrets}
        setNames={getSetNames(secretList)}
      />
      <DeclaredNamesSection
        name="http_action.env"
        label={t`Variables`}
        description={t`The variables the request uses, as {{env.name}}. Their values are set on this instance, on the Variables tab.`}
        addLabel={t`Add a variable`}
        emptyMessage={t`No variables`}
        usedNames={usedNames.env}
        setNames={getSetNames(envList)}
        defaults={envDefaults}
      />
    </Stack>
  );
}

function getNames(items: (HttpRequestSecret | HttpRequestEnv)[] = []) {
  return items.map(({ name }) => name);
}
