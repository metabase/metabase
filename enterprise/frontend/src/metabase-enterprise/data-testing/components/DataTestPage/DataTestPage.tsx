import type { ReactNode } from "react";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { Center } from "metabase/ui";
import type { DataTestRunDetail } from "metabase-types/api";

import type { DataTestByType, RoutedDataTestType } from "../../types";
import { DataTestOverview } from "../DataTestOverview";
import { DataTestRun } from "../DataTestRun";
import { DataTestRuns } from "../DataTestRuns";

type DataTestPageProps<K extends RoutedDataTestType, S> = {
  readonly testType: K;
  readonly view: "overview" | "runs" | "run";
  readonly subject: S | undefined;
  readonly test: DataTestByType[K] | undefined;
  readonly run?: DataTestRunDetail;
  readonly isLoading: boolean;
  readonly error: unknown;
  readonly renderHeader: (subject: S, test: DataTestByType[K]) => ReactNode;
};

export function DataTestPage<K extends RoutedDataTestType, S>({
  testType,
  view,
  subject,
  test,
  run,
  isLoading,
  error,
  renderHeader,
}: DataTestPageProps<K, S>) {
  const isMissingRun = view === "run" && run === undefined;
  const isLoaded = subject !== undefined && test !== undefined && !isMissingRun;
  const isReady = isLoaded && !isLoading && !error;

  if (!isReady) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      </Center>
    );
  }

  return (
    <PageContainer data-testid={`${testType}-test-${view}`}>
      {renderHeader(subject, test)}
      {view === "overview" && (
        <DataTestOverview testType={testType} testId={test.id} />
      )}
      {view === "runs" && <DataTestRuns testType={testType} testId={test.id} />}
      {view === "run" && run !== undefined && (
        <DataTestRun testType={testType} test={test} run={run} />
      )}
    </PageContainer>
  );
}
