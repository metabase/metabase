import { t } from "ttag";

import { skipToken } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useParams } from "metabase/router";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useGetHttpActionQuery } from "metabase-enterprise/api";

import { useHttpActionUsages } from "../../hooks/use-http-action-usages";
import { getTemplateRef } from "../../utils";

import { HttpProviderActionPage } from "./HttpProviderActionPage";
import { HttpRequestActionPage } from "./HttpRequestActionPage";

type HttpActionPageParams = {
  actionId?: string;
  providerId?: string;
  templateId?: string;
  tab?: string;
};

/**
 * The page of a saved HTTP action, at `:actionId/:tab?`, or of a new one: from a template at
 * `new/template/:providerId/:templateId/:tab?`, or blank at `new/:tab?`.
 */
export function HttpActionPage() {
  const { actionId, providerId, templateId, tab } =
    useParams<HttpActionPageParams>();

  if (actionId !== undefined) {
    return <SavedHttpActionPage actionId={actionId} tabSegment={tab} />;
  }
  if (providerId !== undefined && templateId !== undefined) {
    const templateRef = getTemplateRef(providerId, templateId);
    return (
      <HttpProviderActionPage
        key={templateRef}
        action={undefined}
        templateRef={templateRef}
        apps={[]}
        tabSegment={tab}
      />
    );
  }
  return (
    <HttpRequestActionPage action={undefined} apps={[]} tabSegment={tab} />
  );
}

type SavedHttpActionPageProps = {
  actionId: string;
  tabSegment: string | undefined;
};

function SavedHttpActionPage({
  actionId: actionIdParam,
  tabSegment,
}: SavedHttpActionPageProps) {
  const actionId = Urls.extractEntityId(actionIdParam);
  const {
    currentData: action,
    isFetching,
    error,
  } = useGetHttpActionQuery(
    actionId !== undefined ? { id: actionId } : skipToken,
  );
  const usagesQuery = useHttpActionUsages();
  const isLoading =
    (action === undefined && isFetching) || usagesQuery.isLoading;
  const loadingError = error ?? usagesQuery.error;

  if (isLoading || loadingError !== undefined) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={loadingError} />
      </Center>
    );
  }

  const apps =
    action !== undefined
      ? (usagesQuery.usages.get(action.entity_id) ?? [])
      : [];

  // the endpoint serves every type of action, and an id in the URL may name one that isn't an HTTP action
  switch (action?.type) {
    case "http_action":
      return (
        <HttpRequestActionPage
          key={action.id}
          action={action}
          apps={apps}
          tabSegment={tabSegment}
        />
      );
    case "http_action_provider":
      return (
        <HttpProviderActionPage
          key={action.id}
          action={action}
          templateRef={action.http_action_provider.template}
          apps={apps}
          tabSegment={tabSegment}
        />
      );
    default:
      return (
        <Center h="100%">
          <LoadingAndErrorWrapper error={t`HTTP action not found.`} />
        </Center>
      );
  }
}
