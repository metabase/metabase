import { type ReactNode, useMemo } from "react";
import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { useMetadataToasts } from "metabase/common/hooks";
import { RunButton } from "metabase/transforms/components/RunButton";
import { Ellipsified } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useRunTestSuiteMutation } from "metabase-enterprise/api";
import type { DataTestType, TestSuite, TestSuiteRun } from "metabase-types/api";

import {
  type DataTestSuiteRunTriggeredFrom,
  trackDataTestSuiteTriggerManualRun,
} from "../analytics";
import { DataTestHeader } from "../components/DataTestHeader";
import { getDataTestTypeDefinition } from "../test-types";
import type { DataTestTab } from "../types";
import { getRunStatusInfo } from "../utils";

import type {
  SuiteCatalogTest,
  SuiteCatalogTestOf,
} from "./use-suite-test-catalog";
import { getSuiteRunErrorMessage } from "./utils";

type SuiteHeaderProps = {
  suite: TestSuite;
  selectedTab: DataTestTab;
  run?: TestSuiteRun;
  menu?: ReactNode;
};

export function SuiteHeader({
  suite,
  selectedTab,
  run,
  menu,
}: SuiteHeaderProps) {
  return (
    <DataTestHeader
      test={suite}
      testUrl={Urls.dataStudioTestSuite(suite.id)}
      runsUrl={Urls.dataStudioTestSuiteRuns(suite.id)}
      selectedTab={selectedTab}
      run={run}
      menu={menu}
      renderBreadcrumbs={(suiteBreadcrumbs) => (
        <DataStudioBreadcrumbs>
          <Link to={Urls.dataStudioTestSuites()}>{t`Test suites`}</Link>
          {suiteBreadcrumbs}
        </DataStudioBreadcrumbs>
      )}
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
  return catalogTest !== undefined ? (
    <SubjectName catalogTest={catalogTest} />
  ) : null;
}

function SubjectName<K extends DataTestType>({
  catalogTest,
}: {
  catalogTest: SuiteCatalogTestOf<K>;
}) {
  const name = getDataTestTypeDefinition(catalogTest.testType).useSubjectName(
    catalogTest.test,
  );
  return name !== undefined ? <Ellipsified>{name}</Ellipsified> : null;
}
