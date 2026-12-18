import { useElementSize } from "@mantine/hooks";
import type { RowSelectionState, SortingState } from "@tanstack/react-table";
import { useCallback, useEffect, useMemo, useState } from "react";
import { msgid, ngettext, t } from "ttag";

import {
  BulkActionBar,
  BulkActionButton,
} from "metabase/common/components/BulkActionBar";
import { DebouncedSearchInput } from "metabase/common/components/DebouncedSearchInput";
import { SIDEBAR_WIDTH } from "metabase/common/components/DetailSidebar";
import { PaginationControls } from "metabase/common/components/PaginationControls";
import { useRomansVersion } from "metabase/common/components/PrototypeBar/use-romans-version";
import {
  PROTOTYPE_SEARCH_WIDTH,
  PrototypePageHeader,
} from "metabase/common/components/PrototypePageHeader";
import { PrototypeTablePagination } from "metabase/common/components/PrototypeTablePagination";
import { useConfirmation, useToast } from "metabase/common/hooks";
import { usePageInRange } from "metabase/common/hooks/use-page-in-range";
import { useUrlState } from "metabase/common/hooks/use-url-state";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { MonitorHeaderTitle } from "metabase/monitor/components/MonitorHeaderTitle";
import { MonitorMain } from "metabase/monitor/components/MonitorLayout";
import { Sidebar } from "metabase/monitor/components/MonitorLayout/Sidebar";
import { PAGE_SIZE } from "metabase/monitor/constants";
import { useLocation, useNavigate, useParams } from "metabase/router";
import { Flex } from "metabase/ui";
import { extractEntityId } from "metabase/urls";

import { WebhookDetailSidebar } from "../WebhookDetailSidebar";
import { WebhooksFilters } from "../WebhooksFilters";
import { WebhooksTable } from "../WebhooksTable";
import {
  DEFAULT_SORT_COLUMN,
  DEFAULT_SORT_DIRECTION,
  SORT_COLUMN_VALUES,
} from "../constants";
import { useMockWebhooks } from "../mocks/use-mock-webhooks";
import type { RouteParams, Webhook, WebhookId } from "../types";
import { monitorWebhookDetail, monitorWebhooks } from "../urls";
import { buildListParams, hasActiveFilters, urlStateConfig } from "../utils";

export const WebhooksPage = () => {
  usePageTitle(t`Webhooks`);
  const [isRomansVersion] = useRomansVersion();

  const location = useLocation();
  const navigate = useNavigate();
  const { webhookId: webhookIdParam } = useParams<RouteParams>();
  const shownWebhookId = extractEntityId(webhookIdParam);
  const { ref: containerRef, width: containerWidth } = useElementSize();
  const [urlState, { patchUrlState, searchString }] = useUrlState(
    location,
    urlStateConfig,
  );
  const [rowSelection, setRowSelection] = useState<RowSelectionState>({});
  const clearSelection = useCallback(() => setRowSelection({}), []);
  const { modalContent: confirmModal, show: showConfirm } = useConfirmation();
  const [sendToast] = useToast();

  const listParams = useMemo(
    () => buildListParams(urlState, PAGE_SIZE),
    [urlState],
  );
  const {
    data,
    isLoading,
    isFetching,
    error,
    getWebhook,
    setWebhookActive,
    deleteWebhooks,
  } = useMockWebhooks(listParams, urlState.mock);
  const webhooks = useMemo(() => data?.data ?? [], [data]);
  const total = data?.total ?? 0;
  const selectedWebhooks = useMemo(
    () => webhooks.filter((webhook) => rowSelection[String(webhook.id)]),
    [webhooks, rowSelection],
  );
  const selectedCount = selectedWebhooks.length;
  const shownWebhook =
    shownWebhookId !== undefined ? getWebhook(shownWebhookId) : undefined;

  const goToPage = useCallback(
    (page: number) => patchUrlState({ page }, { immediate: true }),
    [patchUrlState],
  );

  // A delete can empty a later page
  usePageInRange({
    page: urlState.page,
    pageSize: PAGE_SIZE,
    total: isFetching || error !== undefined ? undefined : data?.total,
    onPageChange: goToPage,
  });

  useEffect(() => {
    clearSelection();
  }, [
    clearSelection,
    urlState.page,
    urlState.query,
    urlState.active,
    urlState.last_delivery_status,
    urlState.sort_column,
    urlState.sort_direction,
  ]);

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
      const column = SORT_COLUMN_VALUES.find((value) => value === first.id);
      if (column === undefined) {
        return;
      }
      patchUrlState({
        sort_column: column,
        sort_direction: first.desc ? "desc" : "asc",
        page: 0,
      });
    },
    [patchUrlState],
  );

  const handleSearchChange = useCallback(
    (query: string) => patchUrlState({ query, page: 0 }),
    [patchUrlState],
  );

  // Keep page, search, filters and sort in the URL while the sidebar opens,
  // closes, and steps between webhooks
  const navigateToWebhook = useCallback(
    (id: WebhookId | undefined) => {
      navigate({
        pathname:
          id === undefined ? monitorWebhooks() : monitorWebhookDetail(id),
        search: searchString,
      });
    },
    [navigate, searchString],
  );

  const handleSidebarClose = useCallback(
    () => navigateToWebhook(undefined),
    [navigateToWebhook],
  );

  const shownIndex = webhooks.findIndex(
    (webhook) => webhook.id === shownWebhookId,
  );
  const prevWebhookId =
    shownIndex > 0 ? webhooks[shownIndex - 1].id : undefined;
  const nextWebhookId =
    shownIndex !== -1 ? webhooks.at(shownIndex + 1)?.id : undefined;

  const handleToggleActive = useCallback(
    (webhook: Webhook) => setWebhookActive(webhook.id, !webhook.active),
    [setWebhookActive],
  );

  const confirmDelete = useCallback(
    (ids: WebhookId[], title: string) => {
      const count = ids.length;
      showConfirm({
        title,
        message: ngettext(
          msgid`Deliveries to this webhook will stop. This can't be undone.`,
          `Deliveries to these webhooks will stop. This can't be undone.`,
          count,
        ),
        confirmButtonText: t`Delete`,
        onConfirm: () => {
          deleteWebhooks(ids);
          clearSelection();
          sendToast({
            message: ngettext(
              msgid`Deleted ${count} webhook`,
              `Deleted ${count} webhooks`,
              count,
            ),
          });
          if (shownWebhookId !== undefined && ids.includes(shownWebhookId)) {
            navigateToWebhook(undefined);
          }
        },
      });
    },
    [
      clearSelection,
      deleteWebhooks,
      navigateToWebhook,
      sendToast,
      showConfirm,
      shownWebhookId,
    ],
  );

  const handleDeleteSelected = () =>
    confirmDelete(
      selectedWebhooks.map((webhook) => webhook.id),
      ngettext(
        msgid`Delete ${selectedCount} webhook?`,
        `Delete ${selectedCount} webhooks?`,
        selectedCount,
      ),
    );

  const handleDeleteShown = useCallback(
    (webhook: Webhook) => confirmDelete([webhook.id], t`Delete this webhook?`),
    [confirmDelete],
  );

  const hasSearchOrFilters =
    urlState.query !== "" || hasActiveFilters(urlState);

  return (
    <>
      <Flex ref={containerRef} h="100%" wrap="nowrap">
        <MonitorMain>
          {isRomansVersion ? (
            <PrototypePageHeader
              title={t`Webhooks`}
              titleOrder={2}
              // with the column's own gap, this puts 32px between the header and the table
              mb="lg"
            >
              <DebouncedSearchInput
                value={urlState.query}
                flex="none"
                w={PROTOTYPE_SEARCH_WIDTH}
                placeholder={t`Search`}
                aria-label={t`Search webhooks`}
                onChange={handleSearchChange}
              />
              <WebhooksFilters state={urlState} onChange={patchUrlState} />
            </PrototypePageHeader>
          ) : (
            <>
              <MonitorHeaderTitle mb="sm">{t`Webhooks`}</MonitorHeaderTitle>

              <Flex gap="lg" align="center">
                <DebouncedSearchInput
                  value={urlState.query}
                  placeholder={t`Search by name or URL…`}
                  aria-label={t`Search webhooks`}
                  onChange={handleSearchChange}
                />
                <WebhooksFilters state={urlState} onChange={patchUrlState} />
              </Flex>
            </>
          )}

          <WebhooksTable
            webhooks={webhooks}
            error={error}
            isFetching={isFetching}
            isLoading={isLoading}
            page={urlState.page}
            rowSelection={rowSelection}
            shownWebhookId={shownWebhookId}
            sorting={sorting}
            emptyLabel={
              hasSearchOrFilters ? t`No webhooks found` : t`No webhooks yet`
            }
            onSortingChange={handleSortingChange}
            onRowSelectionChange={setRowSelection}
            onRowClick={navigateToWebhook}
            footer={
              isRomansVersion &&
              !isLoading &&
              error === undefined && (
                <PrototypeTablePagination
                  page={urlState.page}
                  pageSize={PAGE_SIZE}
                  itemsLength={webhooks.length}
                  total={total}
                  onPreviousPage={() => goToPage(urlState.page - 1)}
                  onNextPage={() => goToPage(urlState.page + 1)}
                />
              )
            }
          />

          {!isRomansVersion && !isLoading && error === undefined && (
            <Flex justify="end">
              <PaginationControls
                page={urlState.page}
                pageSize={PAGE_SIZE}
                itemsLength={webhooks.length}
                total={total}
                showTotal
                onPreviousPage={() => goToPage(urlState.page - 1)}
                onNextPage={() => goToPage(urlState.page + 1)}
              />
            </Flex>
          )}
        </MonitorMain>

        {shownWebhookId !== undefined && (
          <Sidebar containerWidth={containerWidth} defaultWidth={SIDEBAR_WIDTH}>
            <WebhookDetailSidebar
              webhook={shownWebhook}
              isLoading={isLoading}
              error={error}
              prevWebhookId={prevWebhookId}
              nextWebhookId={nextWebhookId}
              onNavigate={navigateToWebhook}
              onToggleActive={handleToggleActive}
              onDelete={handleDeleteShown}
              onClose={handleSidebarClose}
            />
          </Sidebar>
        )}
      </Flex>

      <BulkActionBar
        opened={selectedCount > 0}
        message={ngettext(
          msgid`${selectedCount} webhook selected`,
          `${selectedCount} webhooks selected`,
          selectedCount,
        )}
      >
        <BulkActionButton danger onClick={handleDeleteSelected}>
          {t`Delete`}
        </BulkActionButton>
        <BulkActionButton onClick={clearSelection}>{t`Clear`}</BulkActionButton>
      </BulkActionBar>

      {confirmModal}
    </>
  );
};
