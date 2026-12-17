import { t } from "ttag";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useSetting } from "metabase/settings";
import {
  TestOverview,
  type TestOverviewProps,
  TestOverviewRun,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type { DataTestId, DataTestType } from "metabase-types/api";

import { useDataTestWithPolling } from "../../hooks/use-data-test-with-polling";
import { useScrollToExpectation } from "../../hooks/use-scroll-to-expectation";
import { useTestLink } from "../../hooks/use-test-link";
import { useTestOverviewRun } from "../../hooks/use-test-overview-run";
import { getDataTestTypeDefinition } from "../../test-types";
import type { DataTestByType } from "../../types";
import { formatDataTestNow } from "../../utils";
import { useTestInputs } from "../DataTestInputsSection/use-test-inputs";
import { DataTestRunButton } from "../DataTestRunButton";
import { renderTestSql } from "../data-card";

import { DatabaseRefusal } from "./DatabaseRefusal";

type DataTestOverviewProps<K extends DataTestType> = {
  testType: K;
  testId: DataTestId;
};

export function DataTestOverview<K extends DataTestType>({
  testType,
  testId,
}: DataTestOverviewProps<K>) {
  const definition = getDataTestTypeDefinition(testType);
  const { test, readOnly, isLoading, error } = useDataTestWithPolling(
    definition,
    testId,
  );
  const { getTestUrl } = definition.useTestUrls();
  const getLink = useTestLink();
  const testUrl = test ? getTestUrl(test) : "";
  const lastRun = useTestOverviewRun(
    test?.last_run,
    test?.last_run && testUrl
      ? getLink(Urls.dataTestRun(testUrl, test.last_run.id))
      : undefined,
  );

  if (test === undefined || isLoading || error != null) {
    return <LoadingAndErrorWrapper loading={isLoading} error={error} />;
  }

  const runProps = {
    lastRun,
    warning: test.database_refusal ? (
      <DatabaseRefusal
        testType={testType}
        databaseRefusal={test.database_refusal}
      />
    ) : readOnly ? (
      t`You don't have permission to run this test.`
    ) : undefined,
    runAction: {
      button: (
        <DataTestRunButton
          testType={testType}
          test={test}
          readOnly={readOnly}
          triggeredFrom="test_overview"
        />
      ),
    },
  };

  if (definition.overview === "query") {
    return <QueryTestOverview key={test.id} test={test} {...runProps} />;
  }

  const { getRunDescription, TestDefinition } = definition.overview;
  return (
    <>
      <TestOverviewRun {...runProps} description={getRunDescription()} />
      <TestDefinition test={test} />
    </>
  );
}

function QueryTestOverview({
  test,
  ...props
}: Omit<TestOverviewProps, "test"> & { test: DataTestByType[DataTestType] }) {
  useScrollToExpectation();
  const systemTimezone = useSetting("system-timezone");
  const inputs = useTestInputs(test.inputs);
  const now =
    "now" in test && test.now
      ? formatDataTestNow(test.now, systemTimezone)
      : null;
  return (
    <TestOverview
      {...props}
      test={{ ...test, inputs, now }}
      renderSql={renderTestSql}
    />
  );
}
