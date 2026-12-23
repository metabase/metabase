import { c, t } from "ttag";

import { MetadataCard } from "metabase/common/data-studio/components/AboutSidebar/MetadataCard";
import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import { DataTestSection } from "metabase/common/data-studio/components/DataTestSection";
import { Stack } from "metabase/ui";
import type {
  ActionTestResult,
  HttpAction,
  HttpActionOwnResponse,
  HttpActionResponse,
  HttpActionResultField,
} from "metabase-types/api";

import { GRAPHQL_DEFAULT_ERROR_MESSAGE } from "../../utils";
import {
  NamedValueRow,
  TemplateCode,
  ValueSourceBadge,
  getValueInEffect,
} from "../HttpDefinitionParts";
import { getTypeLabel } from "../HttpParametersDefinition";

import { HttpActionCacheSection, HttpCacheSection } from "./HttpCacheSection";
import { HttpFailureWhenSection } from "./HttpFailureWhenSection";

const PATH_EXAMPLES = "error.message, errors[0].text, error['detail.text']";

type HttpResponseDefinitionProps = {
  /** The response the action or the service sets itself. */
  response: HttpActionOwnResponse | null | undefined;
  /** The service's response, of which an action uses each part until it sets its own. */
  inherited?: HttpActionResponse | null;
  /** Whether the action's request has a GraphQL body, whose defaults apply to what neither it nor its service sets. */
  isGraphqlBody?: boolean;
  /** The last test that ran, whose `Cache-Control` the action's cache notes when the setting overrides it. */
  testRun?: ActionTestResult;
  /** For an action: the saved one, whose cache can be cleared, and whether it may write, as a POST that isn't a GraphQL query may. */
  actionCache?: {
    action: HttpAction;
    mayWrite: boolean;
  };
};

/** How an action or a service reads the response; an action's GraphQL body sets defaults. */
export function HttpResponseDefinition({
  response,
  inherited,
  isGraphqlBody = false,
  testRun,
  actionCache,
}: HttpResponseDefinitionProps) {
  const ownCache = response?.cache;

  return (
    <Stack gap="2.5rem">
      <DataTestSection
        label={t`Success statuses`}
        description={t`The statuses that count as success. With none, any 2xx does.`}
      >
        <MetadataCard>
          <SuccessStatusRow
            statuses={response?.success_status}
            inherited={inherited?.success_status}
          />
        </MetadataCard>
      </DataTestSection>
      <DataTestSection
        label={t`Error message`}
        description={
          isGraphqlBody
            ? t`Where the message is in an error response, which the app shows: ${PATH_EXAMPLES}. Default: ${GRAPHQL_DEFAULT_ERROR_MESSAGE}`
            : t`Where the message is in an error response, which the app shows: ${PATH_EXAMPLES}. Without one, a short text response is shown as it is.`
        }
      >
        <MetadataCard>
          <ErrorMessageRow
            path={response?.error_message}
            inherited={inherited?.error_message}
            isGraphqlBody={isGraphqlBody}
          />
        </MetadataCard>
      </DataTestSection>
      <DataTestSection
        label={t`Result`}
        description={t`The fields of a successful response that reach the app. Nothing else of the response does. A field without a path is the top-level field of its name.`}
      >
        <MetadataCard withConnector={false}>
          <ResultFieldRows
            result={response?.result}
            inherited={inherited?.result}
          />
        </MetadataCard>
      </DataTestSection>
      <HttpFailureWhenSection
        failureWhen={response?.failure_when}
        inherited={inherited?.failure_when}
        isGraphqlBody={isGraphqlBody}
      />
      {actionCache === undefined ? (
        <HttpCacheSection
          ttlSeconds={ownCache !== false ? ownCache?.ttl_seconds : undefined}
        />
      ) : (
        // an action caches only what its service does, so without a service cache it has no row
        inherited?.cache !== undefined && (
          <HttpActionCacheSection
            cache={ownCache}
            serviceCache={inherited.cache}
            action={actionCache.action}
            mayWrite={actionCache.mayWrite}
            testRun={testRun}
          />
        )
      )}
    </Stack>
  );
}

type SuccessStatusRowProps = {
  statuses: number[] | undefined;
  inherited: number[] | undefined;
};

/** The success statuses, the service's while there are none of its own. */
function SuccessStatusRow({
  statuses = [],
  inherited = [],
}: SuccessStatusRowProps) {
  const isOwn = statuses.length > 0;
  const shownStatuses = isOwn ? statuses : inherited;
  if (shownStatuses.length === 0) {
    return (
      <MetadataRow icon="check" muted>
        {t`Any 2xx`}
      </MetadataRow>
    );
  }
  return (
    <MetadataRow
      icon="check"
      rightSection={!isOwn && <ValueSourceBadge source="service" />}
    >
      {shownStatuses.join(", ")}
    </MetadataRow>
  );
}

type ErrorMessageRowProps = {
  path: string | undefined;
  inherited: string | undefined;
  isGraphqlBody: boolean;
};

/** The path of the error message in effect, and where it comes from when it isn't set here. */
function ErrorMessageRow({
  path,
  inherited,
  isGraphqlBody,
}: ErrorMessageRowProps) {
  const inEffect = getValueInEffect(
    path === "" ? undefined : path,
    inherited,
    isGraphqlBody ? GRAPHQL_DEFAULT_ERROR_MESSAGE : undefined,
  );
  if (inEffect === undefined) {
    return (
      <MetadataRow icon="warning" muted>
        {t`No path`}
      </MetadataRow>
    );
  }
  return (
    <MetadataRow
      icon="warning"
      rightSection={<ValueSourceBadge source={inEffect.source} />}
    >
      <TemplateCode>{inEffect.value}</TemplateCode>
    </MetadataRow>
  );
}

type ResultFieldRowsProps = {
  result: Record<string, HttpActionResultField> | undefined;
  inherited: Record<string, HttpActionResultField> | undefined;
};

/** A row of each result field, with its path and its type: the service's while there are none of its own. */
function ResultFieldRows({
  result = {},
  inherited = {},
}: ResultFieldRowsProps) {
  const ownFields = Object.entries(result);
  const isOwn = ownFields.length > 0;
  const fields = isOwn ? ownFields : Object.entries(inherited);
  if (fields.length === 0) {
    return (
      <MetadataRow icon="field" muted>
        {t`No result fields. The app gets an empty result.`}
      </MetadataRow>
    );
  }
  return fields.map(([name, field]) => (
    <NamedValueRow
      key={name}
      icon="field"
      name={name}
      value={
        typeof field === "string" || field.path === name
          ? undefined
          : field.path
      }
      note={getResultFieldTypeLabel(field)}
      rightSection={!isOwn && <ValueSourceBadge source="service" />}
    />
  ));
}

function getResultFieldTypeLabel(field: HttpActionResultField): string {
  if (typeof field === "string") {
    return getTypeLabel(field);
  }
  if (field.type === "enum") {
    const values = field.values.join(", ");
    return c("{0} is the values a result field can have").t`Enum: ${values}`;
  }
  return getTypeLabel(field.type);
}
