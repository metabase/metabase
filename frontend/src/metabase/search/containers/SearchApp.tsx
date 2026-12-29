import { useDidUpdate } from "@mantine/hooks";
import { useCallback, useMemo } from "react";
import { useLatest } from "react-use";
import { jt, t } from "ttag";

import { useSearchQuery } from "metabase/api";
import { EmptyState } from "metabase/common/components/EmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PaginationControls } from "metabase/common/components/PaginationControls";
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

  const { data, error, isFetching, requestId, refetch } = useSearchQuery(query);

  // Opening the same search again leaves the query's arguments unchanged, so
  // retry it here if it failed, as when a worktree's search index was still
  // being built.
  const latestError = useLatest(error);
  useDidUpdate(() => {
    if (latestError.current != null) {
      refetch();
    }
  }, [location.key]);
  const list = useMemo(() => data?.data ?? [], [data?.data]);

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
          {(error || isFetching) && (
            <LoadingAndErrorWrapper error={error} loading={isFetching} />
          )}

          {!error && !isFetching && list.length === 0 && (
            <Paper shadow="lg" p="2rem">
              <EmptyState
                title={t`Didn't find anything`}
                message={t`There weren't any results for your search.`}
                illustrationElement={<NoObjectError mb="-1.5rem" />}
              />
            </Paper>
          )}

          {!error && !isFetching && list.length > 0 && (
            <Box>
              <SearchResultSection
                totalResults={data?.total ?? 0}
                isTotalCapped={data?.total_capped ?? false}
                results={list}
                searchEngine={data?.engine}
                searchRequestId={requestId}
                searchTerm={searchText}
                page={page}
                pageSize={PAGE_SIZE}
              />
              <Group justify="flex-end" align="center" my="1rem">
                <PaginationControls
                  showTotal={!data?.total_capped}
                  pageSize={PAGE_SIZE}
                  page={page}
                  itemsLength={list.length}
                  total={data?.total ?? 0}
                  onNextPage={() => advancePage(1)}
                  onPreviousPage={() => advancePage(-1)}
                />
              </Group>
            </Box>
          )}
        </Box>
      </Flex>
    </Flex>
  );
}
