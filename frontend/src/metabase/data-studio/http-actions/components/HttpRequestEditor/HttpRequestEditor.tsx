import { useMemo } from "react";
import { t } from "ttag";
import _ from "underscore";

import {
  useListHttpRequestEnvsQuery,
  useListHttpRequestSecretsQuery,
} from "metabase/api";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { useSelector } from "metabase/redux";
import { getApplicationName } from "metabase/selectors/whitelabel";
import { Alert, Group, Icon, Select, Stack, Switch } from "metabase/ui";
import type {
  HttpRequestEnv,
  HttpRequestMethod,
  HttpRequestSecret,
} from "metabase-types/api";

import {
  DEFAULT_TIMEOUT_MS,
  type HttpActionEditorDraft,
  type HttpActionErrors,
  MAX_TIMEOUT_MS,
  getErrorMessages,
  getRequestPlaceholderNames,
  setRequestMethod,
} from "../../hooks/use-http-action-draft";
import { NUMBER_INPUT_WIDTH, getPlaceholderOptions } from "../../utils";
import { HttpActionErrorList } from "../HttpActionErrorList";
import { OptionalNumberInput } from "../OptionalNumberInput";

import { DeclaredNamesSection } from "./DeclaredNamesSection";
import { HttpRequestBodyEditor } from "./HttpRequestBodyEditor";
import { AddEntryButton, HttpRequestEntryList } from "./HttpRequestEntryList";
import { PlaceholderInput } from "./PlaceholderInput";

const QUERY_KEY = "http_action.request.query";
const HEADERS_KEY = "http_action.request.headers";

const HTTP_REQUEST_METHODS: HttpRequestMethod[] = [
  "GET",
  "POST",
  "PUT",
  "PATCH",
  "DELETE",
];

export type HttpRequestEditorValue = Pick<
  HttpActionEditorDraft,
  "request" | "secrets" | "env"
>;

type HttpRequestEditorProps = {
  value: HttpRequestEditorValue;
  /** The slugs of the action's parameters, which `{{params.*}}` placeholders complete to. */
  parameterSlugs: string[];
  errors: HttpActionErrors;
  readOnly: boolean;
  onChange: (value: HttpRequestEditorValue) => void;
};

export function HttpRequestEditor({
  value,
  parameterSlugs,
  errors,
  readOnly,
  onChange,
}: HttpRequestEditorProps) {
  const { request } = value;
  const { data: secrets } = useListHttpRequestSecretsQuery();
  const { data: envs } = useListHttpRequestEnvsQuery();
  const usedNames = useMemo(
    () => getRequestPlaceholderNames(request),
    [request],
  );
  const placeholderOptions = useMemo(
    () =>
      getPlaceholderOptions({
        params: parameterSlugs,
        secrets: _.uniq([...value.secrets, ...getNames(secrets)]),
        env: _.uniq([...value.env, ...getNames(envs)]),
      }),
    [parameterSlugs, value.secrets, value.env, secrets, envs],
  );
  const setRequest = (nextRequest: typeof request) =>
    onChange({ ...value, request: nextRequest });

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
            onChange={(method) => setRequest(setRequestMethod(request, method))}
          />
          <PlaceholderInput
            flex={1}
            value={request.url}
            placeholder="https://crm.example.com/deals/{{params.deal_id}}"
            placeholderOptions={placeholderOptions}
            disabled={readOnly}
            aria-label={t`URL`}
            onChange={(url) => setRequest({ ...request, url })}
          />
        </Group>
        <HttpActionErrorList
          messages={[
            ...getErrorMessages(errors, "http_action.request.method"),
            ...getErrorMessages(errors, "http_action.request.url"),
          ]}
        />
      </TitleSection>
      <TitleSection
        withCard={false}
        asRegion
        label={t`Query parameters`}
        actions={
          !readOnly && (
            <AddEntryButton
              label={t`Add query parameter`}
              entries={request.query}
              onChange={(query) => setRequest({ ...request, query })}
            />
          )
        }
      >
        <HttpRequestEntryList
          entries={request.query}
          errorKey={QUERY_KEY}
          errors={errors}
          nameLabel={t`Query parameter name`}
          valueLabel={t`Query parameter value`}
          namePlaceholder="page"
          valuePlaceholder="{{params.page}}"
          emptyMessage={t`No query parameters`}
          placeholderOptions={placeholderOptions}
          readOnly={readOnly}
          onChange={(query) => setRequest({ ...request, query })}
        />
        <HttpActionErrorList
          messages={getErrorMessages(errors, QUERY_KEY, { withRows: false })}
        />
      </TitleSection>
      <TitleSection
        withCard={false}
        asRegion
        label={t`Headers`}
        actions={
          !readOnly && (
            <AddEntryButton
              label={t`Add header`}
              entries={request.headers}
              onChange={(headers) => setRequest({ ...request, headers })}
            />
          )
        }
      >
        <HttpRequestEntryList
          entries={request.headers}
          errorKey={HEADERS_KEY}
          errors={errors}
          nameLabel={t`Header name`}
          valueLabel={t`Header value`}
          namePlaceholder="Authorization"
          valuePlaceholder="Bearer {{secrets.api_token}}"
          emptyMessage={t`No headers`}
          placeholderOptions={placeholderOptions}
          readOnly={readOnly}
          onChange={(headers) => setRequest({ ...request, headers })}
        />
        <HttpActionErrorList
          messages={getErrorMessages(errors, HEADERS_KEY, { withRows: false })}
        />
      </TitleSection>
      <HttpRequestBodyEditor
        request={request}
        placeholderOptions={placeholderOptions}
        errors={errors}
        readOnly={readOnly}
        onChange={setRequest}
      />
      <TitleSection
        withCard={false}
        asRegion
        label={t`Timeout`}
        description={t`How long to wait for the response, in milliseconds, up to 30,000.`}
      >
        <OptionalNumberInput
          maw={NUMBER_INPUT_WIDTH}
          value={request.timeoutMs}
          placeholder={String(DEFAULT_TIMEOUT_MS)}
          min={1}
          max={MAX_TIMEOUT_MS}
          clampBehavior="strict"
          allowDecimal={false}
          disabled={readOnly}
          aria-label={t`Timeout`}
          onChange={(timeoutMs) => setRequest({ ...request, timeoutMs })}
        />
        <HttpActionErrorList
          messages={getErrorMessages(errors, "http_action.request.timeout_ms")}
        />
      </TitleSection>
      <IdentitySection
        isEnabled={request.signIdentity ?? false}
        errorMessages={getErrorMessages(
          errors,
          "http_action.request.sign_identity",
        )}
        readOnly={readOnly}
        onChange={(signIdentity) => setRequest({ ...request, signIdentity })}
      />
      <DeclaredNamesSection
        label={t`Secrets`}
        description={t`The secrets the request uses, as {{secrets.name}}. Their values are set on this instance, on the Secrets tab.`}
        addLabel={t`Add a secret`}
        emptyMessage={t`No secrets`}
        names={value.secrets}
        usedNames={usedNames.secrets}
        setNames={getSetNames(secrets)}
        errorMessages={getErrorMessages(errors, "http_action.secrets")}
        readOnly={readOnly}
        onChange={(names) => onChange({ ...value, secrets: names })}
      />
      <DeclaredNamesSection
        label={t`Variables`}
        description={t`The variables the request uses, as {{env.name}}. Their values are set on this instance, on the Variables tab.`}
        addLabel={t`Add a variable`}
        emptyMessage={t`No variables`}
        names={value.env}
        usedNames={usedNames.env}
        setNames={getSetNames(envs)}
        errorMessages={getErrorMessages(errors, "http_action.env")}
        readOnly={readOnly}
        onChange={(names) => onChange({ ...value, env: names })}
      />
    </Stack>
  );
}

type NamedValue = HttpRequestSecret | HttpRequestEnv;

function getNames(items: NamedValue[] = []): string[] {
  return items.map(({ name }) => name);
}

function getSetNames(items: NamedValue[] | undefined) {
  return items === undefined
    ? undefined
    : new Set(items.filter((item) => item.set).map(({ name }) => name));
}

type IdentitySectionProps = {
  isEnabled: boolean;
  errorMessages: string[];
  readOnly: boolean;
  onChange: (isEnabled: boolean) => void;
};

function IdentitySection({
  isEnabled,
  errorMessages,
  readOnly,
  onChange,
}: IdentitySectionProps) {
  const applicationName = useSelector(getApplicationName);

  return (
    <TitleSection label={t`Identity`} withCard={false} asRegion>
      <Switch
        label={t`Send the user's identity`}
        // eslint-disable-next-line metabase/no-literal-metabase-strings -- HTTP header name
        description={t`Adds an X-Metabase-Identity header: a token that says who the user is, signed with the JWT SSO secret, which the service checks with the same secret.`}
        checked={isEnabled}
        disabled={readOnly}
        onChange={(event) => onChange(event.currentTarget.checked)}
      />
      <Alert color="warning" icon={<Icon name="warning" />}>
        {t`Any service that holds the JWT SSO secret can create ${applicationName} logins for anyone, admins included. Only send the identity to services that already hold it, such as your own backend that issues login tokens.`}
      </Alert>
      <HttpActionErrorList messages={errorMessages} />
    </TitleSection>
  );
}
