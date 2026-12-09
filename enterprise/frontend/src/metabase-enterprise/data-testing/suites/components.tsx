import { useMemo } from "react";
import { t } from "ttag";

import {
  skipToken,
  useGetActionQuery,
  useGetCardQuery,
  useGetMeasureQuery,
  useGetSegmentQuery,
  useGetTransformQuery,
} from "metabase/api";
import { Link } from "metabase/common/components/Link";
import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { useMetadataToasts } from "metabase/common/hooks";
import { RunButton } from "metabase/transforms/components/RunButton";
import { Ellipsified } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useRunTestSuiteMutation } from "metabase-enterprise/api";
import type { TestSuite, TestSuiteRun } from "metabase-types/api";

import {
  type DataTestSuiteRunTriggeredFrom,
  trackDataTestSuiteTriggerManualRun,
} from "../analytics";
import {
  DataTestRunTitle,
  getDataTestRunBreadcrumbs,
} from "../components/DataTestRunTitle";
import { getRunStatusInfo } from "../utils";

import type { SuiteCatalogTest } from "./use-suite-test-catalog";
import { getSuiteRunErrorMessage } from "./utils";

type SuiteHeaderProps = {
  suite: TestSuite;
  run?: TestSuiteRun;
};

export function SuiteHeader({ suite, run }: SuiteHeaderProps) {
  const suiteUrl = Urls.dataStudioTestSuite(suite.id);
  const runsUrl = Urls.dataStudioTestSuiteRuns(suite.id);
  const tabs: PillTab[] = [
    { label: t`Overview`, to: suiteUrl },
    {
      label: t`Runs`,
      to: runsUrl,
      isSelected: (pathname: string) => pathname.startsWith(runsUrl),
    },
  ];

  return (
    <PaneHeader
      title={
        <PanelHeaderTitle>
          {run !== undefined ? (
            <DataTestRunTitle startTime={run.start_time} />
          ) : (
            suite.name
          )}
        </PanelHeaderTitle>
      }
      icon="test_tube"
      tabs={run === undefined ? <PillTabNavigation tabs={tabs} /> : undefined}
      breadcrumbs={
        <DataStudioBreadcrumbs>
          <Link to={Urls.dataStudioTestSuites()}>{t`Test suites`}</Link>
          {run !== undefined
            ? getDataTestRunBreadcrumbs({
                testName: suite.name,
                testUrl: suiteUrl,
                runsUrl,
                run,
              })
            : suite.name}
        </DataStudioBreadcrumbs>
      }
      data-testid="test-suite-header"
    />
  );
}

type RunSuiteButtonProps = {
  suite: TestSuite;
  triggeredFrom: DataTestSuiteRunTriggeredFrom;
};

export function RunSuiteButton({ suite, triggeredFrom }: RunSuiteButtonProps) {
  const [runSuite, { isLoading }] = useRunTestSuiteMutation({
    fixedCacheKey: `run-test-suite-${suite.id}`,
  });
  const run = useMemo(() => getRunStatusInfo(suite.last_run), [suite.last_run]);
  const { sendErrorToast } = useMetadataToasts();

  const handleRun = async () => {
    trackDataTestSuiteTriggerManualRun({ suiteId: suite.id, triggeredFrom });
    const { error } = await runSuite(suite.id);
    if (error) {
      sendErrorToast(getSuiteRunErrorMessage(error));
    }
  };

  return (
    <RunButton
      id={suite.id}
      run={run}
      isLoading={isLoading}
      isDisabled={suite.members.length === 0}
      isMetered={suite.members.some(
        (member) => member.test_type === "transform",
      )}
      onRun={handleRun}
    />
  );
}

export function SuiteTestSubject({
  catalogTest,
}: {
  catalogTest: SuiteCatalogTest | undefined;
}) {
  const transform = useGetTransformQuery(
    catalogTest?.testType === "transform"
      ? catalogTest.test.transform_id
      : skipToken,
  );
  const card = useGetCardQuery(
    catalogTest?.testType === "card"
      ? { id: catalogTest.test.card_id }
      : skipToken,
  );
  const segment = useGetSegmentQuery(
    catalogTest?.testType === "segment"
      ? catalogTest.test.segment_id
      : skipToken,
  );
  const action = useGetActionQuery(
    catalogTest?.testType === "action"
      ? { id: catalogTest.test.action_id }
      : skipToken,
  );
  const measure = useGetMeasureQuery(
    catalogTest?.testType === "measure"
      ? catalogTest.test.measure_id
      : skipToken,
  );

  const name =
    transform.data?.name ??
    card.data?.name ??
    segment.data?.name ??
    action.data?.name ??
    measure.data?.name;

  return name !== undefined ? <Ellipsified>{name}</Ellipsified> : null;
}
