import { t } from "ttag";

import { MetadataCard } from "metabase/common/data-studio/components/AboutSidebar/MetadataCard";
import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import { Alert, Icon } from "metabase/ui";
import type { HttpActionFailureCondition } from "metabase-types/api";

import {
  GRAPHQL_DEFAULT_FAILURE_WHEN,
  getFailureConditionLabel,
} from "../../utils";
import {
  FormSection,
  type ValueSource,
  ValueSourceBadge,
} from "../HttpActionForm";

const FAILURE_CONDITION_ICON_NAME = "ban";

type HttpFailureWhenSectionProps = {
  /** The conditions the action or the service sets itself; undefined while it sets none. */
  failureWhen: readonly HttpActionFailureCondition[] | undefined;
  /** The service's conditions, which an action uses until it sets its own. */
  inherited: readonly HttpActionFailureCondition[] | undefined;
  isGraphqlBody: boolean;
};

/**
 * The conditions that fail a success status. Without any of the action's own, the service's apply, else a GraphQL
 * body's default; an empty list of its own replaces them with none.
 */
export function HttpFailureWhenSection({
  failureWhen,
  inherited,
  isGraphqlBody,
}: HttpFailureWhenSectionProps) {
  const defaults = getDefaultConditions(inherited, isGraphqlBody);
  const source = failureWhen === undefined ? defaults?.source : undefined;
  const conditions = failureWhen ?? defaults?.conditions ?? [];

  return (
    <FormSection
      label={t`Failure when`}
      description={getFailureWhenDescription(isGraphqlBody)}
    >
      <MetadataCard withConnector={false}>
        {conditions.length > 0 ? (
          conditions.map((condition, index) => (
            <MetadataRow
              key={index}
              icon={FAILURE_CONDITION_ICON_NAME}
              rightSection={
                source !== undefined && <ValueSourceBadge source={source} />
              }
            >
              {getFailureConditionLabel(condition)}
            </MetadataRow>
          ))
        ) : (
          <MetadataRow icon={FAILURE_CONDITION_ICON_NAME} muted>
            {isGraphqlBody
              ? t`No conditions, not even the GraphQL default. Only the status decides.`
              : t`No conditions. Only the status decides.`}
          </MetadataRow>
        )}
      </MetadataCard>
      {isGraphqlBody && failureWhen?.length === 0 && (
        <Alert color="warning" icon={<Icon name="warning" />}>
          {t`A response with errors counts as a success.`}
        </Alert>
      )}
    </FormSection>
  );
}

/** The conditions an action uses while it sets none of its own, and where they come from. */
function getDefaultConditions(
  inherited: readonly HttpActionFailureCondition[] | undefined,
  isGraphqlBody: boolean,
):
  | { source: ValueSource; conditions: readonly HttpActionFailureCondition[] }
  | undefined {
  if (inherited !== undefined) {
    return { source: "service", conditions: inherited };
  }
  if (isGraphqlBody) {
    return { source: "default", conditions: GRAPHQL_DEFAULT_FAILURE_WHEN };
  }
  return undefined;
}

function getFailureWhenDescription(isGraphqlBody: boolean): string {
  const description = t`A success status still fails when one of these matches.`;
  if (!isGraphqlBody) {
    return description;
  }
  return [
    description,
    t`For a GraphQL body, a response with errors fails by default. Conditions of the action's own replace the default, so they drop the errors check unless they list it.`,
  ].join(" ");
}
