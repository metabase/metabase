import { useCallback, useMemo } from "react";
import { jt, t } from "ttag";

import { useSearchQuery } from "metabase/api";
import { EmptyState } from "metabase/common/components/EmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PaginationControls } from "metabase/common/components/PaginationControls";
import { SAMPLE_SEARCH_RESULTS } from "metabase/common/components/SearchResult/sample-search-results";
import {
  MeasuredSkeleton,
  SkeletonSwap,
} from "metabase/common/components/Skeletons";
import { NoObjectError } from "metabase/common/components/errors/NoObjectError";
import {
  getFiltersFromLocation,
  getSearchTextFromLocation,
} from "metabase/common/search";
import type { URLSearchFilterQueryParams } from "metabase/common/search/types";
import { usePageTitle } from "metabase/hooks/use-page-title";
import type { To } from "metabase/router";
import { queryToSearch, useLocation, useNavigate } from "metabase/router";
import { SearchSidebar } from "metabase/search/components/SearchSidebar";
import { SearchResultSection } from "metabase/search/containers/SearchResultSection";
import { PAGE_SIZE } from "metabase/search/containers/constants";
import {
  getPageFromLocation,
  getSearchAppQuery,
} from "metabase/search/search-app-query";
import { Box, Flex, Group, Paper, Stack, Text } from "metabase/ui";
import type { SearchResult } from "metabase-types/api";

import S from "./SearchApp.module.css";

export function SearchApp() {
  const location = useLocation();
  const navigate = useNavigate();

  usePageTitle(t`Search`);

  const page = getPageFromLocation(location);

  const searchText = useMemo(
    () => getSearchTextFromLocation(location),
    [location],
  );

  const searchFilters = useMemo(
    () => getFiltersFromLocation(location),
    [location],
  );
  const query = useMemo(() => getSearchAppQuery(location), [location]);

  const onChangeLocation = useCallback(
    (nextLocation: To) => navigate(nextLocation),
    [navigate],
  );

  const onFilterChange = useCallback(
    (newFilters: URLSearchFilterQueryParams) => {
      onChangeLocation({
        pathname: "/search",
        search: queryToSearch({ q: searchText.trim(), ...newFilters }),
      });
    },
    [onChangeLocation, searchText],
  );

  const advancePage = (howMany = 1) => {
    onChangeLocation({
      pathname: "/search",
      search: queryToSearch({
        q: searchText.trim(),
        ...searchFilters,
        page: String(page + howMany),
      }),
    });
  };

  // `currentData` is only for the current query, so a new search or page
  // doesn't show the previous one's results while it loads.
  const {
    currentData: data,
    error,
    isFetching,
    requestId,
  } = useSearchQuery(query);
  const list = useMemo(() => data?.data ?? [], [data?.data]);
  const isLoading = isFetching && !data;

  return (
    <Flex className={S.main} data-testid="search-app">
      <Text size="xl" fw={700}>
        {jt`Results for "${searchText}"`}
      </Text>
      <Flex className={S.body}>
        <Stack className={S.controls}>
          <SearchSidebar value={searchFilters} onChange={onFilterChange} />
        </Stack>
        <Box flex={1}>
          {!!error && <LoadingAndErrorWrapper error={error} />}

          {!error && !isLoading && list.length === 0 && (
            <Paper shadow="lg" p="2rem">
              <EmptyState
                title={t`Didn't find anything`}
                message={t`There weren't any results for your search.`}
                illustrationElement={<NoObjectError mb="-1.5rem" />}
              />
            </Paper>
          )}

          {!error && (isLoading || list.length > 0) && (
            <SkeletonSwap
              loading={isLoading}
              skeleton={
                <MeasuredSkeleton>
                  <SearchResultsPage
                    results={SAMPLE_SEARCH_RESULTS}
                    total={SAMPLE_SEARCH_RESULTS.length}
                    isTotalCapped={false}
                    page={0}
                  />
                </MeasuredSkeleton>
              }
            >
              <SearchResultsPage
                results={list}
                isTotalCapped={data?.total_capped ?? false}
                total={data?.total ?? 0}
                searchEngine={data?.engine}
                searchRequestId={requestId}
                searchTerm={searchText}
                page={page}
                onNextPage={() => advancePage(1)}
                onPreviousPage={() => advancePage(-1)}
              />
            </SkeletonSwap>
          )}
        </Box>
      </Flex>
    </Flex>
  );
}

type SearchResultsPageProps = {
  results: SearchResult[];
  total: number;
  isTotalCapped: boolean;
  searchEngine?: string;
  searchRequestId?: string;
  searchTerm?: string;
  page: number;
  onNextPage?: () => void;
  onPreviousPage?: () => void;
};

/** A page of results and the controls to page through them. */
const SearchResultsPage = ({
  results,
  total,
  isTotalCapped,
  searchEngine,
  searchRequestId,
  searchTerm,
  page,
  onNextPage,
  onPreviousPage,
}: SearchResultsPageProps) => (
  <Box>
    <SearchResultSection
      totalResults={total}
      isTotalCapped={isTotalCapped}
      results={results}
      searchEngine={searchEngine}
      searchRequestId={searchRequestId}
      searchTerm={searchTerm}
      page={page}
      pageSize={PAGE_SIZE}
    />
    <Group justify="flex-end" align="center" my="1rem">
      <PaginationControls
        showTotal={!isTotalCapped}
        pageSize={PAGE_SIZE}
        page={page}
        itemsLength={results.length}
        total={total}
        onNextPage={onNextPage}
        onPreviousPage={onPreviousPage}
      />
    </Group>
  </Box>
);
