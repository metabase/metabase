import type { ReactNode } from "react";

import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { Center } from "metabase/ui";
import type { DataTestRunDetail, DataTestType } from "metabase-types/api";

import type { DataTestByType } from "../../types";
import { DataTestOverview } from "../DataTestOverview";
import { DataTestRun } from "../DataTestRun";
import { DataTestRuns } from "../DataTestRuns";

type DataTestPageProps<K extends DataTestType> = {
  readonly testType: K;
  readonly view: "overview" | "runs" | "run";
  readonly test: DataTestByType[K] | undefined;
  readonly run?: DataTestRunDetail;
  readonly isLoading: boolean;
  readonly error: unknown;
  readonly header: ReactNode;
};

export function DataTestPage<K extends DataTestType>({
  testType,
  view,
  test,
  run,
  isLoading,
  error,
  header,
}: DataTestPageProps<K>) {
  const isMissingRun = view === "run" && run === undefined;
  const isReady = test !== undefined && !isMissingRun && !isLoading && !error;

  if (!isReady) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      </Center>
    );
  }

  return (
    <PageContainer data-testid={`${testType}-test-${view}`}>
      {header}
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
