import { t } from "ttag";

import { skipToken, useGetHttpActionQuery } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useParams } from "metabase/router";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";

import { useHttpActionUsages } from "../../hooks/use-http-action-usages";

import { HttpProviderActionPage } from "./HttpProviderActionPage";
import { HttpRequestActionPage } from "./HttpRequestActionPage";

type HttpActionPageParams = {
  actionId?: string;
  tab?: string;
};

/** The page of a new HTTP action, at `new/:tab?`, or of a saved one, at `:actionId/:tab?`. */
export function HttpActionPage() {
  const { actionId, tab } = useParams<HttpActionPageParams>();

  return actionId === undefined ? (
    <HttpRequestActionPage action={undefined} apps={[]} tabSegment={tab} />
  ) : (
    <SavedHttpActionPage actionId={actionId} tabSegment={tab} />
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
