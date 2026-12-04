import { useMemo } from "react";
import { t } from "ttag";
import _ from "underscore";

import { getErrorMessage } from "metabase/api/utils";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Alert, Card, Icon, Loader, Text } from "metabase/ui";
import type { ResolvedHttpAction } from "metabase-types/api";

import {
  getHttpActionEditorDraft,
  getHttpActionSaveErrors,
} from "../../hooks/use-http-action-draft";
import type { HttpProviderActionResolution } from "../../hooks/use-http-provider-action-draft";
import { HttpActionErrorList } from "../HttpActionErrorList";
import { HttpRequestEditor } from "../HttpRequestEditor";

type ResolvedRequestSectionProps = {
  resolution: HttpProviderActionResolution;
  /** Why the draft can't be resolved yet. */
  blocker: string | undefined;
  /** The errors of the last resolve or save that no other section shows. */
  errorMessages: string[];
  /** Whether the page offers to detach the action, which is how its request gets edited. */
  isDetachable: boolean;
};

export function ResolvedRequestSection({
  resolution: { resolved, isCurrent, error },
  blocker,
  errorMessages,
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
      <HttpActionErrorList messages={errorMessages} />
      {blocker !== undefined && (
        <Text c="text-secondary">{t`The request can't be resolved yet: ${blocker}`}</Text>
      )}
      {error !== undefined && (
        <Text c="text-secondary">{getResolveErrorMessage(error)}</Text>
      )}
      {resolved !== undefined && !isCurrent && (
        <Alert color="warning" icon={<Icon name="warning" />}>
          {t`This request is from before your latest changes.`}
        </Alert>
      )}
      {resolved !== undefined && <ResolvedRequestEditor resolved={resolved} />}
      {isWaiting && <Loader size="sm" />}
    </TitleSection>
  );
}

function getResolveErrorMessage(error: unknown): string {
  return _.isEmpty(getHttpActionSaveErrors(error))
    ? t`The request couldn't be resolved: ${getErrorMessage(error)}`
    : t`The request can't be resolved until what's marked is fixed.`;
}

type ResolvedRequestEditorProps = {
  resolved: ResolvedHttpAction;
};

function ResolvedRequestEditor({ resolved }: ResolvedRequestEditorProps) {
  const { http_action: definition } = resolved;
  const value = useMemo(
    () => getHttpActionEditorDraft("", definition),
    [definition],
  );

  return (
    <Card withBorder>
      <HttpRequestEditor
        value={value}
        parameterSlugs={(definition.parameters ?? []).map(({ slug }) => slug)}
        errors={{}}
        envDefaults={resolved.env_defaults}
        readOnly
        onChange={_.noop}
      />
    </Card>
  );
}
