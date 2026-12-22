import { useElementSize } from "@mantine/hooks";
import type { RowSelectionState, SortingState } from "@tanstack/react-table";
import { useCallback, useEffect, useMemo, useState } from "react";
import { t } from "ttag";

import {
  useBulkNotificationActionMutation,
  useGetAdminNotificationCountsQuery,
  useLazyAdminListNotificationsQuery,
} from "metabase/api";
import {
  BulkActionBar,
  BulkActionButton,
} from "metabase/common/components/BulkActionBar";
import { DebouncedSearchInput } from "metabase/common/components/DebouncedSearchInput";
import { SIDEBAR_WIDTH } from "metabase/common/components/DetailSidebar";
import { PaginationControls } from "metabase/common/components/PaginationControls";
import { getTabCount } from "metabase/common/components/PillTabNavigation";
import { useAbortableQuery } from "metabase/common/hooks/use-abortable-query";
import { useConfirmation } from "metabase/common/hooks/use-confirmation";
import { useUrlState } from "metabase/common/hooks/use-url-state";
import { MonitorHeaderTitle } from "metabase/monitor/components/MonitorHeaderTitle";
import { MonitorMain } from "metabase/monitor/components/MonitorLayout";
import { Sidebar } from "metabase/monitor/components/MonitorLayout/Sidebar";
import { PAGE_SIZE } from "metabase/monitor/constants";
import { useDispatch } from "metabase/redux";
import { addUndo } from "metabase/redux/undo";
import { useLocation, useNavigate, useParams } from "metabase/router";
import { Flex } from "metabase/ui";
import * as Urls from "metabase/urls";
import type {
  AdminNotification,
  NotificationId,
  UserId,
} from "metabase-types/api";
import { isDashboardNotification } from "metabase-types/guards";

import { ChangeOwnerModal } from "../ChangeOwnerModal";
import { NotificationDetailSidebar } from "../NotificationDetailSidebar";
import { NotificationsFilters } from "../NotificationsFilters";
import { NotificationsTable } from "../NotificationsTable";
import { NotificationsTabs } from "../NotificationsTabs";
import {
  trackAlertsManagementAlertOpened,
  trackAlertsManagementAlertsDeleted,
  trackAlertsManagementOwnerChanged,
  trackAlertsManagementSearchPerformed,
} from "../analytics";

import {
  DEFAULT_SORT_COLUMN,
  DEFAULT_SORT_DIRECTION,
  SORT_COLUMN_VALUES,
} from "./constants";
import type { RouteParams } from "./types";
import { buildListParams, urlStateConfig } from "./utils";

export const NotificationsAdminPage = () => {
  const location = useLocation();
  const { notificationId: notificationIdParam } = useParams<RouteParams>();
  const notificationId = Urls.extractEntityId(notificationIdParam);
  const { ref: containerRef, width: containerWidth } = useElementSize();
  const dispatch = useDispatch();
  const navigate = useNavigate();
  const [urlState, { patchUrlState }] = useUrlState(location, urlStateConfig);
  const [rowSelection, setRowSelection] = useState<RowSelectionState>({});
  const clearSelected = useCallback(() => setRowSelection({}), []);
  const [isChangeOwnerOpened, setIsChangeOwnerOpened] = useState(false);

  const { modalContent: confirmContent, show: showConfirm } = useConfirmation();

  const { data, isLoading, isFetching, error } = useAbortableQuery(
    useLazyAdminListNotificationsQuery,
    buildListParams(urlState, PAGE_SIZE),
  );
  const notifications = useMemo(() => data?.data ?? [], [data?.data]);
  const total = data?.total ?? 0;
  const selectedNotifications = useMemo(
    () => notifications.filter((n) => rowSelection[String(n.id)]),
    [notifications, rowSelection],
  );
  const selectedCount = selectedNotifications.length;

  const { currentData: counts, isError: isCountsError } =
    useGetAdminNotificationCountsQuery(undefined, {
      refetchOnMountOrArgChange: true,
    });

  const [bulkAction, { isLoading: isBulkLoading }] =
    useBulkNotificationActionMutation();

  useEffect(() => {
    clearSelected();
  }, [
    clearSelected,
    urlState.page,
    urlState.active,
    urlState.tab,
    urlState.last_send_status,
    urlState.creator_active,
    urlState.query,
    urlState.channel,
    urlState.recipient_email,
    urlState.payload_type,
    urlState.dashboard_id,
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
      const column = SORT_COLUMN_VALUES.find((col) => col === first.id);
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

  const handleRowClick = (id: NotificationId) => {
    trackAlertsManagementAlertOpened(id, "table_row");
    navigate(Urls.monitorNotificationDetail(id));
  };

  const handleSearchChange = (query: string) => {
    if (query !== "") {
      trackAlertsManagementSearchPerformed();
    }
    patchUrlState({ query, page: 0 });
  };

  const handleSidebarClose = useCallback(() => {
    navigate(Urls.monitorNotifications());
  }, [navigate]);

  const deleteNotifications = useCallback(
    async (
      notificationIds: NotificationId[],
      triggeredFrom: "bulk_action_bar" | "detail_sidebar",
    ) => {
      const count = notificationIds.length;
      try {
        await bulkAction({
          notification_ids: notificationIds,
          action: "archive",
        }).unwrap();
        trackAlertsManagementAlertsDeleted(triggeredFrom, "success", count);
        dispatch(
          addUndo({
            message:
              count === 1
                ? t`Deleted 1 notification`
                : t`Deleted ${count} notifications`,
          }),
        );
        clearSelected();
        if (
          notificationId !== undefined &&
          notificationIds.includes(notificationId)
        ) {
          navigate(Urls.monitorNotifications());
        }
      } catch {
        trackAlertsManagementAlertsDeleted(triggeredFrom, "failure", count);
        dispatch(
          addUndo({
            variant: "negative",
            message: t`Could not delete notifications.`,
          }),
        );
      }
    },
    [bulkAction, clearSelected, dispatch, notificationId, navigate],
  );

  const handleDeleteBulk = useCallback(() => {
    const count = selectedNotifications.length;
    showConfirm({
      title:
        count === 1
          ? t`Delete 1 notification?`
          : t`Delete ${count} notifications?`,
      message: t`Recipients will stop receiving these notifications.`,
      confirmButtonText: t`Delete`,
      confirmButtonProps: { color: "negative" },
      size: "md",
      onConfirm: () =>
        deleteNotifications(
          selectedNotifications.map((n) => n.id),
          "bulk_action_bar",
        ),
    });
  }, [deleteNotifications, selectedNotifications, showConfirm]);

  const handleSidebarDelete = useCallback(
    (notification: AdminNotification) => {
      const isSubscription = isDashboardNotification(notification);
      showConfirm({
        title: isSubscription
          ? t`Delete this subscription?`
          : t`Delete this alert?`,
        message: isSubscription
          ? t`Recipients will stop receiving this subscription.`
          : t`Recipients will stop receiving this alert.`,
        confirmButtonText: t`Delete`,
        confirmButtonProps: { color: "negative" },
        onConfirm: () =>
          deleteNotifications([notification.id], "detail_sidebar"),
      });
    },
    [deleteNotifications, showConfirm],
  );

  const handleChangeOwnerConfirm = useCallback(
    async (creatorId: UserId) => {
      const count = selectedNotifications.length;
      try {
        await bulkAction({
          notification_ids: selectedNotifications.map((n) => n.id),
          action: "change-creator",
          creator_id: creatorId,
        }).unwrap();
        trackAlertsManagementOwnerChanged("success", count);
        dispatch(
          addUndo({
            message:
              count === 1
                ? t`Changed owner for 1 notification`
                : t`Changed owner for ${count} notifications`,
          }),
        );
        clearSelected();
        setIsChangeOwnerOpened(false);
      } catch {
        trackAlertsManagementOwnerChanged("failure", count);
        dispatch(
          addUndo({
            variant: "negative",
            message: t`Could not change owner.`,
          }),
        );
      }
    },
    [bulkAction, selectedNotifications, clearSelected, dispatch],
  );

  const isSidebarOpen = notificationId !== undefined;
  const allTabCount = getTabCount({
    value: counts?.all,
    isError: isCountsError,
  });
  const failingTabCount = getTabCount({
    value: counts?.failing,
    isError: isCountsError,
  });
  const ownerlessTabCount = getTabCount({
    value: counts?.ownerless,
    isError: isCountsError,
  });

  const { prevNotificationId, nextNotificationId, notificationSummary } =
    useMemo(() => {
      if (notificationId === undefined) {
        return {
          prevNotificationId: undefined,
          nextNotificationId: undefined,
          notificationSummary: undefined,
        };
      }
      const index = notifications.findIndex((n) => n.id === notificationId);
      if (index === -1) {
        return {
          prevNotificationId: undefined,
          nextNotificationId: undefined,
          notificationSummary: undefined,
        };
      }
      return {
        prevNotificationId: index > 0 ? notifications[index - 1].id : undefined,
        nextNotificationId:
          index < notifications.length - 1
            ? notifications[index + 1].id
            : undefined,
        notificationSummary: notifications[index],
      };
    }, [notificationId, notifications]);

  return (
    <>
      <Flex ref={containerRef} h="100%" wrap="nowrap">
        <MonitorMain>
          <MonitorHeaderTitle mb="sm">{t`Alerts management`}</MonitorHeaderTitle>

          <NotificationsTabs
            tab={urlState.tab}
            allCount={allTabCount}
            failingCount={failingTabCount}
            ownerlessCount={ownerlessTabCount}
            onChange={(patch) => patchUrlState({ ...patch, page: 0 })}
          />

          <Flex gap="lg" align="center">
            <DebouncedSearchInput
              value={urlState.query}
              placeholder={t`Search by question, dashboard or owner…`}
              onChange={handleSearchChange}
            />
            <NotificationsFilters state={urlState} onChange={patchUrlState} />
          </Flex>

          <NotificationsTable
            notifications={notifications}
            error={error}
            isFetching={isFetching}
            isLoading={isLoading}
            page={urlState.page}
            rowSelection={rowSelection}
            selectedDetailId={notificationId}
            sorting={sorting}
            onSortingChange={handleSortingChange}
            onRowSelectionChange={setRowSelection}
            onRowClick={handleRowClick}
          />

          {!isLoading && error === undefined && (
            <Flex justify="end">
              <PaginationControls
                page={urlState.page}
                pageSize={PAGE_SIZE}
                itemsLength={notifications.length}
                total={total}
                showTotal
                onPreviousPage={() =>
                  patchUrlState(
                    { page: urlState.page - 1 },
                    { immediate: true },
                  )
                }
                onNextPage={() =>
                  patchUrlState(
                    { page: urlState.page + 1 },
                    { immediate: true },
                  )
                }
              />
            </Flex>
          )}
        </MonitorMain>

        {isSidebarOpen && (
          <Sidebar containerWidth={containerWidth} defaultWidth={SIDEBAR_WIDTH}>
            <NotificationDetailSidebar
              notificationId={notificationId}
              notificationSummary={notificationSummary}
              isBulkLoading={isBulkLoading}
              prevNotificationId={prevNotificationId}
              nextNotificationId={nextNotificationId}
              onClose={handleSidebarClose}
              onDelete={handleSidebarDelete}
            />
          </Sidebar>
        )}
      </Flex>

      <BulkActionBar
        opened={selectedCount > 0}
        message={
          selectedCount === 1
            ? t`1 notification selected`
            : t`${selectedCount} notifications selected`
        }
      >
        <BulkActionButton
          danger
          onClick={handleDeleteBulk}
          disabled={isBulkLoading}
        >
          {t`Delete`}
        </BulkActionButton>
        <BulkActionButton
          onClick={() => setIsChangeOwnerOpened(true)}
          disabled={isBulkLoading}
        >
          {t`Change owner`}
        </BulkActionButton>
        <BulkActionButton onClick={clearSelected}>{t`Clear`}</BulkActionButton>
      </BulkActionBar>

      <ChangeOwnerModal
        key={String(isChangeOwnerOpened)}
        opened={isChangeOwnerOpened}
        notifications={selectedNotifications}
        isSubmitting={isBulkLoading}
        onClose={() => setIsChangeOwnerOpened(false)}
        onConfirm={handleChangeOwnerConfirm}
      />

      {confirmContent}
    </>
  );
};
