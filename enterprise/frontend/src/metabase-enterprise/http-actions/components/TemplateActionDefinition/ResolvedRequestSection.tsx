import { t } from "ttag";
import _ from "underscore";

import { getErrorMessage } from "metabase/api/utils";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Alert, Card, Icon, Loader, Text } from "metabase/ui";

import {
  ErrorList,
  type HttpActionFormResolution,
  getSaveErrors,
} from "../HttpActionForm";
import { HttpRequestView } from "../HttpRequestEditor";

type ResolvedRequestSectionProps = {
  resolution: HttpActionFormResolution;
  /** The keys of the errors that other sections show; it lists the rest. */
  placedErrorKeys: readonly string[];
  /** Whether the page offers to detach the action, which is how its request gets edited. */
  isDetachable: boolean;
};

export function ResolvedRequestSection({
  resolution: { resolved, isCurrent, error, blocker },
  placedErrorKeys,
  isDetachable,
}: ResolvedRequestSectionProps) {
  const isWaiting =
    resolved === undefined && blocker === undefined && error === undefined;

  return (
    <TitleSection
      label={t`Resolved request`}
      withCard={false}
      asRegion
      description={
        isDetachable
          ? t`What the action sends, from the template with this config and these bindings. Detach the action to edit it.`
          : t`What the action sends, from the template with this config and these bindings.`
      }
    >
      <ErrorList prefix="" except={placedErrorKeys} />
      {blocker !== undefined && (
        <Text c="text-secondary">{t`The request can't be resolved yet: ${blocker}`}</Text>
      )}
      {error !== undefined && (
        <Text c="text-secondary">
          {hasFieldErrors(error)
            ? t`The request can't be resolved until what's marked is fixed.`
            : t`The request couldn't be resolved: ${getErrorMessage(error)}`}
        </Text>
      )}
      {resolved !== undefined && !isCurrent && (
        <Alert color="warning" icon={<Icon name="warning" />}>
          {t`This request is from before your latest changes.`}
        </Alert>
      )}
      {resolved !== undefined && (
        <Card withBorder>
          <HttpRequestView
            definition={resolved.http_action}
            envDefaults={resolved.env_defaults}
          />
        </Card>
      )}
      {isWaiting && <Loader size="sm" />}
    </TitleSection>
  );
}

/** Whether a refused resolve is about parts of the definition, which their sections mark. */
export function hasFieldErrors(error: unknown): boolean {
  return !_.isEmpty(getSaveErrors(error));
}
