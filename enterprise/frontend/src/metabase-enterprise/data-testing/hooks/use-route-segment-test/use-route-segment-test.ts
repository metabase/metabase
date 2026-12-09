import { t } from "ttag";

import { skipToken, useGetSegmentQuery } from "metabase/api";
import { useLoadTableWithMetadata } from "metabase/common/data-studio/hooks/use-load-table-with-metadata";
import { useParams } from "metabase/router";
import * as Urls from "metabase/urls";
import { useGetSegmentTestQuery } from "metabase-enterprise/api";

import { useSegmentTestUrls } from "../use-segment-test-urls";

type SegmentTestRouteParams = {
  tableId: string;
  segmentId: string;
  testId: string;
};

export function useRouteSegmentTest() {
  const params = useParams<SegmentTestRouteParams>();
  const tableId = Urls.extractEntityId(params.tableId);
  const segmentId = Urls.extractEntityId(params.segmentId);
  const testId = Urls.extractEntityId(params.testId);
  const urls = useSegmentTestUrls();
  const {
    data: segment,
    isLoading: isLoadingSegment,
    error: segmentError,
  } = useGetSegmentQuery(segmentId ?? skipToken);
  const {
    table,
    isLoading: isLoadingTable,
    error: tableError,
  } = useLoadTableWithMetadata(segment?.table_id);
  const {
    currentData: test,
    isFetching: isFetchingTest,
    error: testError,
  } = useGetSegmentTestQuery(testId ?? skipToken);
  const isLoadingTest = isFetchingTest && test === undefined;

  const isLoading = isLoadingSegment || isLoadingTable || isLoadingTest;
  const isMissing =
    urls === null ||
    segmentId === undefined ||
    testId === undefined ||
    (segment !== undefined && segment.table_id !== tableId) ||
    (test !== undefined && test.segment_id !== segmentId);
  const notFoundError = !isLoading && isMissing ? t`Not found.` : undefined;

  return {
    segment,
    table,
    test: isMissing ? undefined : test,
    urls,
    isLoading,
    error: segmentError ?? tableError ?? testError ?? notFoundError,
  };
}
