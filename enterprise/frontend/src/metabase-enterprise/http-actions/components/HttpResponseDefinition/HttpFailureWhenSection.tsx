import { t } from "ttag";

import { MetadataCard } from "metabase/common/data-studio/components/AboutSidebar/MetadataCard";
import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import { DataTestSection } from "metabase/common/data-studio/components/DataTestSection";
import { Alert, Icon } from "metabase/ui";
import type { HttpActionFailureCondition } from "metabase-types/api";

import {
  GRAPHQL_DEFAULT_FAILURE_WHEN,
  getFailureConditionLabel,
} from "../../utils";
import { ValueSourceBadge, getValueInEffect } from "../HttpDefinitionParts";

const FAILURE_CONDITION_ICON_NAME = "ban";

/**
 * The conditions in effect and where they come from: the action's own, else its service's, else a GraphQL body's
 * default.
 */
export function getFailureWhenInEffect(
  failureWhen: readonly HttpActionFailureCondition[] | undefined,
  inherited: readonly HttpActionFailureCondition[] | undefined,
  isGraphqlBody: boolean,
) {
  return getValueInEffect(
    failureWhen,
    inherited,
    isGraphqlBody ? GRAPHQL_DEFAULT_FAILURE_WHEN : undefined,
  );
}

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
  const inEffect = getFailureWhenInEffect(
    failureWhen,
    inherited,
    isGraphqlBody,
  );
  const conditions = inEffect?.value ?? [];

  return (
    <DataTestSection
      label={t`Failure when`}
      description={getFailureWhenDescription(isGraphqlBody)}
    >
      <MetadataCard withConnector={false}>
        {conditions.length > 0 ? (
          conditions.map((condition, index) => (
            <MetadataRow
              key={index}
              icon={FAILURE_CONDITION_ICON_NAME}
              rightSection={<ValueSourceBadge source={inEffect?.source} />}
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
    </DataTestSection>
  );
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
