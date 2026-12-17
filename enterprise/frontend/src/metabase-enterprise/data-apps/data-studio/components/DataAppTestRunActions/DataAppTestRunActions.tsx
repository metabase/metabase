import { useEffect } from "react";
import { t } from "ttag";

import { collectionApi } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { getUserIsAdmin } from "metabase/current-user";
import {
  PLUGIN_DATA_APPS,
  PLUGIN_DATA_TESTING,
  PLUGIN_DEPENDENCIES,
} from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { useLocation, useParams } from "metabase/router";
import { Anchor, Group, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  dataAppApi,
  dataTestRunApi,
  dependencyApi,
} from "metabase-enterprise/api";
import { getDataTestTypeDefinition } from "metabase-enterprise/data-testing/test-types";
import type {
  DataTestByType,
  DataTestSubjectId,
} from "metabase-enterprise/data-testing/types";
import type {
  DataApp,
  DataTestRunDetail,
  DataTestType,
} from "metabase-types/api";

import { getAppItemsRequest } from "../../pages/DataAppTestsPage/use-dependency-tests";
import { getDependencies } from "../../pages/DataAppTestsPage/utils";
import { getFixTestPrompt } from "../../test-prompts";

import { CopyFailureButton } from "./CopyFailureButton";
import { FixInMBCodeButton } from "./FixInMBCodeButton";
import { getReadableFailure } from "./prompt-access";

type DataAppTestRunActionsProps<K extends DataTestType> = {
  testType: K;
  test: DataTestByType[K];
  run: DataTestRunDetail;
};

export function DataAppTestRunActions<K extends DataTestType>({
  testType,
  test,
  run,
}: DataAppTestRunActionsProps<K>) {
  const { search } = useLocation();
  const { testId, runId } = useParams<{ testId: string; runId: string }>();
  const slug = new URLSearchParams(search).get("dataApp");
  const isAdmin = useSelector(getUserIsAdmin);
  const { isFetching: isFetchingRun } =
    dataTestRunApi.endpoints.getDataTestRun.useQueryState(run.id);

  // The URL identifies a candidate app. Membership comes from its readable dependencies.
  const readableFailure =
    PLUGIN_DATA_APPS.isEnabled &&
    PLUGIN_DATA_TESTING.isEnabled &&
    isAdmin &&
    slug &&
    /^[\w-]+$/.test(slug) &&
    !isFetchingRun &&
    run.id === Urls.extractEntityId(runId) &&
    test.id === Urls.extractEntityId(testId)
      ? getReadableFailure({ testType, test, run })
      : null;
  if (!readableFailure || !slug) {
    return null;
  }

  return (
    <AppFailureActions
      key={slug}
      slug={slug}
      testType={testType}
      subjectId={getDataTestTypeDefinition(testType).getSubjectId(test)}
      readableFailure={readableFailure}
    />
  );
}

type FailureProps = {
  testType: DataTestType;
  subjectId: DataTestSubjectId;
  readableFailure: NonNullable<ReturnType<typeof getReadableFailure>>;
};

// The tree may have primed the cache. Start each lookup only after the
// previous permission check succeeds for this visit.
function AppFailureActions({
  slug,
  ...props
}: FailureProps & { slug: string }) {
  const [loadApp, { currentData: app, isFetching, isError }] =
    dataAppApi.useLazyGetDataAppQuery();
  useEffect(() => {
    loadApp(slug);
  }, [loadApp, slug]);
  if (
    isFetching ||
    isError ||
    app?.slug !== slug ||
    !app.entity_id ||
    !app.resource_collection_id
  ) {
    return null;
  }
  return <DependencyFailureActions app={app} {...props} />;
}

function DependencyFailureActions({
  app,
  testType,
  subjectId,
  readableFailure,
}: FailureProps & { app: DataApp }) {
  const [loadItems, items] = collectionApi.useLazyListCollectionItemsQuery();
  const [loadGraph, graph] = dependencyApi.useLazyGetDependencyGraphQuery();
  const withGraph = PLUGIN_DEPENDENCIES.isEnabled;
  useEffect(() => {
    loadItems(getAppItemsRequest(app.resource_collection_id));
    if (withGraph) {
      loadGraph({ type: "data-app", id: app.id });
    }
  }, [app.id, app.resource_collection_id, loadItems, loadGraph, withGraph]);

  if (
    items.isUninitialized ||
    items.isFetching ||
    (withGraph && (graph.isUninitialized || graph.isFetching))
  ) {
    return null;
  }
  const dependencies = getDependencies(
    app,
    items.isSuccess ? (items.currentData?.data ?? []) : [],
    withGraph && graph.isSuccess ? graph.currentData : undefined,
  );
  const dependency = dependencies.find(
    ({ type, id }) => type === testType && id === subjectId,
  );
  if (!dependency) {
    return null;
  }

  const failure = {
    appName: app.name,
    dependencyName: dependency.name,
    ...readableFailure,
  };
  const prompt = getFixTestPrompt(failure);
  return (
    <Stack gap="sm">
      <Anchor
        component={Link}
        to={Urls.dataStudioDataAppTests(app.slug)}
        size="sm"
      >
        {t`Back to ${failure.appName} tests`}
      </Anchor>
      <Group gap="lg" justify="end">
        <FixInMBCodeButton prompt={prompt} />
        {typeof navigator.clipboard?.writeText === "function" && (
          <CopyFailureButton text={prompt} />
        )}
      </Group>
    </Stack>
  );
}
