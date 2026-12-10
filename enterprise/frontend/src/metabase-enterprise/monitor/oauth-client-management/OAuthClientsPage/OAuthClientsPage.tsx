import type { SortingState } from "@tanstack/react-table";
import { useCallback } from "react";
import { t } from "ttag";

import { DebouncedSearchInput } from "metabase/common/components/DebouncedSearchInput";
import { PaginationControls } from "metabase/common/components/PaginationControls";
import { useAbortableQuery } from "metabase/common/hooks/use-abortable-query";
import { usePageInRange } from "metabase/common/hooks/use-page-in-range";
import { useUrlState } from "metabase/common/hooks/use-url-state";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { MonitorHeaderTitle } from "metabase/monitor/components/MonitorHeaderTitle";
import { MonitorMain } from "metabase/monitor/components/MonitorLayout";
import { PAGE_SIZE } from "metabase/monitor/constants";
import { getTabChange } from "metabase/monitor/tab-change";
import { useLocation } from "metabase/router";
import { Flex, Text } from "metabase/ui";
import { useLazyListOAuthClientsQuery } from "metabase-enterprise/api";

import { OAuthClientsTable } from "../OAuthClientsTable";
import { OAuthClientsTabs } from "../OAuthClientsTabs";

import {
  DEFAULT_SORT_COLUMN,
  DEFAULT_SORT_DIRECTION,
  TAB_SORT_COLUMNS,
  TAB_SORT_CONFIG,
} from "./constants";
import { buildListParams, urlStateConfig } from "./utils";

export const OAuthClientsPage = () => {
  usePageTitle(t`OAuth clients`);

  const location = useLocation();
  const [urlState, { patchUrlState }] = useUrlState(location, urlStateConfig);

  const { data, isLoading, isFetching, error } = useAbortableQuery(
    useLazyListOAuthClientsQuery,
    buildListParams(urlState, PAGE_SIZE),
  );
  const clients = data?.data;
  const total = data?.total ?? 0;
  const isRevokedTab = urlState.tab === "revoked";

  const goToPage = useCallback(
    (page: number) => patchUrlState({ page }, { immediate: true }),
    [patchUrlState],
  );

  usePageInRange({
    page: urlState.page,
    pageSize: PAGE_SIZE,
    total: isFetching || error !== undefined ? undefined : data?.total,
    onPageChange: goToPage,
  });

  const sorting: SortingState = [
    {
      id: urlState.sort_column,
      desc: urlState.sort_direction === "desc",
    },
  ];

  const handleSortingChange = useCallback(
    (next: SortingState) => {
      if (next.length === 0) {
        patchUrlState({
          sort_column: DEFAULT_SORT_COLUMN,
          sort_direction: DEFAULT_SORT_DIRECTION,
          page: 0,
        });
        return;
      }
      const [first] = next;
      const column = TAB_SORT_COLUMNS[urlState.tab].find(
        (value) => value === first.id,
      );
      if (column === undefined) {
        return;
      }
      patchUrlState({
        sort_column: column,
        sort_direction: first.desc ? "desc" : "asc",
        page: 0,
      });
    },
    [patchUrlState, urlState.tab],
  );

  const handleSearchChange = useCallback(
    (query: string) => patchUrlState({ query, page: 0 }),
    [patchUrlState],
  );

  return (
    <Flex h="100%" wrap="nowrap">
      <MonitorMain>
        <MonitorHeaderTitle mb="sm">{t`OAuth clients`}</MonitorHeaderTitle>

        <OAuthClientsTabs
          tab={urlState.tab}
          onChange={(tab) =>
            patchUrlState(getTabChange(urlState, tab, TAB_SORT_CONFIG))
          }
        />

        {isRevokedTab && (
          <Text size="sm" c="text-secondary">
            {t`Revoked clients are kept on record.`}
          </Text>
        )}

        <Flex gap="md" align="center">
          <DebouncedSearchInput
            value={urlState.query}
            placeholder={t`Search by name, client ID or redirect URI…`}
            aria-label={t`Search OAuth clients`}
            onChange={handleSearchChange}
          />
        </Flex>

        <OAuthClientsTable
          clients={clients}
          error={error}
          isFetching={isFetching}
          isRevokedTab={isRevokedTab}
          page={urlState.page}
          sorting={sorting}
          emptyLabel={
            isRevokedTab
              ? t`Clients you revoke will appear here.`
              : t`No active clients`
          }
          onSortingChange={handleSortingChange}
        />

        {!isLoading && error === undefined && (
          <Flex justify="end">
            <PaginationControls
              page={urlState.page}
              pageSize={PAGE_SIZE}
              itemsLength={clients?.length ?? 0}
              total={total}
              showTotal
              onPreviousPage={() =>
                patchUrlState({ page: urlState.page - 1 }, { immediate: true })
              }
              onNextPage={() =>
                patchUrlState({ page: urlState.page + 1 }, { immediate: true })
              }
            />
          </Flex>
        )}
      </MonitorMain>
    </Flex>
  );
};
