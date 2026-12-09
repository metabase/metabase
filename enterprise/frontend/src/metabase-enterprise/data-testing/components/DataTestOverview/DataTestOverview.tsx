import { skipToken } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import type { DataTestId } from "metabase-types/api";

import { useDataTestWithPolling } from "../../hooks/use-data-test-with-polling";
import { getDataTestTypeDefinition } from "../../test-types";
import type { RoutedDataTestType } from "../../types";
import { DataTestRunButton } from "../DataTestRunButton";

import { DataTestRunSection } from "./DataTestRunSection";

type DataTestOverviewProps<K extends RoutedDataTestType> = {
  testType: K;
  testId: DataTestId;
};

/** The last run of one test, a button to run it, and what the test checks. */
export function DataTestOverview<K extends RoutedDataTestType>({
  testType,
  testId,
}: DataTestOverviewProps<K>) {
  const definition = getDataTestTypeDefinition(testType);
  const {
    data: test,
    isLoading: isLoadingTest,
    error: testError,
  } = useDataTestWithPolling(definition, testId);
  const {
    readOnly,
    isLoading: isLoadingReadOnly,
    error: readOnlyError,
  } = definition.useReadOnly({
    subjectId: test !== undefined ? definition.getSubjectId(test) : skipToken,
    tests: test !== undefined ? [test] : [],
  });

  const { getTestRunsUrl } = definition.useTestUrls();

  const isLoading = isLoadingTest || isLoadingReadOnly;
  const isReady = test !== undefined && !isLoading && readOnlyError == null;

  if (!isReady) {
    return (
      <LoadingAndErrorWrapper
        loading={isLoading}
        error={testError ?? readOnlyError}
      />
    );
  }

  const { TestDefinition } = definition;

  return (
    <>
      <DataTestRunSection
        lastRun={test.last_run}
        description={definition.getRunDescription()}
        runsUrl={getTestRunsUrl(test)}
        runButton={
          <DataTestRunButton
            testType={testType}
            test={test}
            readOnly={readOnly}
            triggeredFrom="test_overview"
          />
        }
      />
      <TestDefinition test={test} />
    </>
  );
}
