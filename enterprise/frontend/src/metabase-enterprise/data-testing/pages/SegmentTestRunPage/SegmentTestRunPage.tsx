import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { Center } from "metabase/ui";

import { DataTestRun } from "../../components/DataTestRun";
import { SegmentTestHeader } from "../../components/SegmentTestHeader";
import { useRouteDataTestRun } from "../../hooks/use-route-data-test-run";
import { useRouteSegmentTest } from "../../hooks/use-route-segment-test";

export function SegmentTestRunPage() {
  const { segment, table, test, urls, isLoading, error } =
    useRouteSegmentTest();
  const {
    run,
    isLoading: isLoadingRun,
    error: runError,
  } = useRouteDataTestRun("segment", test?.id);

  const isReady =
    segment !== undefined &&
    table !== undefined &&
    test !== undefined &&
    urls !== null &&
    run !== undefined &&
    !isLoading &&
    !isLoadingRun &&
    !error;

  if (!isReady) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper
          loading={isLoading || isLoadingRun}
          error={error ?? runError}
        />
      </Center>
    );
  }

  return (
    <PageContainer data-testid="segment-test-run">
      <SegmentTestHeader
        segment={segment}
        table={table}
        test={test}
        urls={urls}
        selectedTab="runs"
        run={run}
      />
      <DataTestRun testType="segment" test={test} run={run} />
    </PageContainer>
  );
}
