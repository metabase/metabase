import { useElementSize } from "@mantine/hooks";
import type { SortingState } from "@tanstack/react-table";
import { useCallback, useMemo } from "react";
import { t } from "ttag";

import { skipToken, useGetUserQuery } from "metabase/api";
import { DebouncedSearchInput } from "metabase/common/components/DebouncedSearchInput";
import {
  SIDEBAR_WIDTH,
  useDetailSidebarRouting,
} from "metabase/common/components/DetailSidebar";
import { PaginationControls } from "metabase/common/components/PaginationControls";
import type { UserOption } from "metabase/common/components/UserPicker";
import { useAbortableQuery } from "metabase/common/hooks/use-abortable-query";
import { usePageInRange } from "metabase/common/hooks/use-page-in-range";
import { useUrlState } from "metabase/common/hooks/use-url-state";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { MonitorHeaderTitle } from "metabase/monitor/components/MonitorHeaderTitle";
import { MonitorMain } from "metabase/monitor/components/MonitorLayout";
import { Sidebar } from "metabase/monitor/components/MonitorLayout/Sidebar";
import { PAGE_SIZE } from "metabase/monitor/constants";
import { getTabChange } from "metabase/monitor/tab-change";
import { getTimePresetCutoff } from "metabase/monitor/time-presets";
import { useLocation, useParams } from "metabase/router";
import { Flex, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import { useLazyListOAuthClientsQuery } from "metabase-enterprise/api";
import type { OAuthClient } from "metabase-types/api";

import { OAuthClientDetailSidebar } from "../OAuthClientDetailSidebar";
import { OAuthClientsFilters } from "../OAuthClientsFilters";
import { OAuthClientsTable } from "../OAuthClientsTable";
import { OAuthClientsTabs } from "../OAuthClientsTabs";

import {
  DEFAULT_SORT_COLUMN,
  DEFAULT_SORT_DIRECTION,
  TAB_SORT_COLUMNS,
  TAB_SORT_CONFIG,
} from "./constants";
import type { RouteParams } from "./types";
import { buildListParams, urlStateConfig } from "./utils";

const getClientId = (client: OAuthClient) => client.client_id;

export const OAuthClientsPage = () => {
  usePageTitle(t`OAuth clients`);

  const location = useLocation();
  const { clientId } = useParams<RouteParams>();
  const { ref: containerRef, width: containerWidth } = useElementSize();
  const [urlState, { patchUrlState, searchString }] = useUrlState(
    location,
    urlStateConfig,
  );

  const cutoffs = useMemo(
    () => ({
      registeredAfter: getTimePresetCutoff(urlState.registered),
      lastUsedAfter: getTimePresetCutoff(urlState.last_used),
    }),
    [urlState.registered, urlState.last_used],
  );

  const { data, isLoading, isFetching, error } = useAbortableQuery(
    useLazyListOAuthClientsQuery,
    buildListParams(urlState, PAGE_SIZE, cutoffs),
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

  const { data: filteredUser } = useGetUserQuery(urlState.user ?? skipToken);
  const selectedUser: UserOption | null = useMemo(
    () =>
      filteredUser === undefined || filteredUser.id !== urlState.user
        ? null
        : { id: filteredUser.id, label: filteredUser.common_name },
    [filteredUser, urlState.user],
  );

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

  const {
    navigateToItem: navigateToClient,
    closeSidebar,
    prevId: prevClientId,
    nextId: nextClientId,
    selectedItem: clientFromPage,
  } = useDetailSidebarRouting({
    items: clients,
    getItemId: getClientId,
    selectedId: clientId,
    search: searchString,
    listPath: Urls.monitorOAuthClients(),
    getDetailPath: Urls.monitorOAuthClientDetail,
  });

  return (
    <Flex ref={containerRef} h="100%" wrap="nowrap">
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
          <OAuthClientsFilters
            state={urlState}
            selectedUser={selectedUser}
            onChange={patchUrlState}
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
          onRowClick={navigateToClient}
          selectedClientId={clientId}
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

      {clientId !== undefined && (
        <Sidebar containerWidth={containerWidth} defaultWidth={SIDEBAR_WIDTH}>
          <OAuthClientDetailSidebar
            clientId={clientId}
            clientFromPage={clientFromPage}
            prevClientId={prevClientId}
            nextClientId={nextClientId}
            onNavigate={navigateToClient}
            onClose={closeSidebar}
          />
        </Sidebar>
      )}
    </Flex>
  );
};
