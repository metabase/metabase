import { t } from "ttag";

import { skipToken } from "metabase/api";
import { Link } from "metabase/common/components/Link";
import { getUserIsAdmin } from "metabase/current-user";
import { PLUGIN_DATA_APPS, PLUGIN_DATA_TESTING } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { useLocation, useParams } from "metabase/router";
import { Anchor } from "metabase/ui";
import * as Urls from "metabase/urls";
import { dataTestRunApi, useGetDataAppQuery } from "metabase-enterprise/api";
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

import { useAppTestDependencies } from "../../pages/DataAppTestsPage/use-dependency-tests";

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
  const {
    currentData: app,
    isFetching,
    isError,
  } = useGetDataAppQuery(readableFailure && slug ? slug : skipToken, {
    refetchOnMountOrArgChange: true,
  });
  if (
    !readableFailure ||
    isFetching ||
    isError ||
    app?.slug !== slug ||
    !app.entity_id ||
    !app.resource_collection_id
  ) {
    return null;
  }

  return (
    <DependencyFailureActions
      app={app}
      testType={testType}
      subjectId={getDataTestTypeDefinition(testType).getSubjectId(test)}
      readableFailure={readableFailure}
    />
  );
}

type DependencyFailureActionsProps = {
  app: DataApp;
  testType: DataTestType;
  subjectId: DataTestSubjectId;
  readableFailure: NonNullable<ReturnType<typeof getReadableFailure>>;
};

function DependencyFailureActions({
  app,
  testType,
  subjectId,
  readableFailure,
}: DependencyFailureActionsProps) {
  const { dependencies, items, graph } = useAppTestDependencies(app, {
    refetchOnMountOrArgChange: true,
  });
  if (items.isFetching || graph.isFetching) {
    return null;
  }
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
  return (
    <Anchor
      component={Link}
      to={Urls.dataStudioDataAppTests(app.slug)}
      size="sm"
    >
      {t`Back to ${failure.appName} tests`}
    </Anchor>
  );
}
