import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo, useState } from "react";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils/errors";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useRomansVersion } from "metabase/common/components/PrototypeBar/use-romans-version";
import { useTableCardProps } from "metabase/common/components/PrototypeBar/use-table-card-props";
import {
  PROTOTYPE_PAGE_PADDING_TOP,
  PROTOTYPE_PAGE_PADDING_X,
  PROTOTYPE_SEARCH_WIDTH,
  PrototypePageHeader,
  PrototypeTopBar,
} from "metabase/common/components/PrototypePageHeader";
import { PrototypeSkeletonCrossfade } from "metabase/common/components/PrototypeSkeletonCrossfade";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { useConfirmation, useToast } from "metabase/common/hooks";
import { getUser } from "metabase/current-user";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useSelector } from "metabase/redux";
import { useLocation, useNavigate, useParams } from "metabase/router";
import {
  Button,
  Card,
  Flex,
  Icon,
  Stack,
  TextInput,
  TreeTable,
  TreeTableSkeleton,
  useTreeTableInstance,
} from "metabase/ui";
import { extractEntityId } from "metabase/urls";

import {
  CreateQualityCheckModal,
  type NewQualityCheck,
} from "../../components/CreateQualityCheckModal";
import {
  NO_FILTERS,
  QualityCheckFilterPopover,
} from "../../components/QualityCheckFilterPopover";
import { QualityCheckSidesheet } from "../../components/QualityCheckSidesheet";
import {
  MOCK_MODES,
  useMockQualityChecks,
} from "../../hooks/use-mock-quality-checks";
import { MOCK_TABLES } from "../../mocks";
import type {
  QualityCheck,
  QualityCheckId,
  UpdateQualityCheckRequest,
} from "../../types";
import { qualityCheck, qualityCheckList } from "../../urls";
import {
  getAdjacentCheckIds,
  matchesFilters,
  matchesSearchQuery,
} from "../../utils";

import S from "./QualityCheckListPage.module.css";
import { getQualityCheckColumns } from "./columns";

type RouteParams = {
  checkId?: string;
};

const SKELETON_COLUMN_WIDTHS = [0.3, 0.15, 0.13, 0.14, 0.1, 0.14];

const getNodeId = (check: QualityCheck) => String(check.id);

const globalFilterFn = (
  row: Row<QualityCheck>,
  _columnId: string,
  searchQuery: string,
) => matchesSearchQuery(row.original, searchQuery);

export function QualityCheckListPage() {
  usePageTitle(t`Quality checks`);
  const [isRomansVersion] = useRomansVersion();
  const tableCardProps = useTableCardProps();

  const { search } = useLocation();
  const navigate = useNavigate();
  const { checkId: checkIdParam } = useParams<RouteParams>();
  const selectedCheckId = extractEntityId(checkIdParam);
  const currentUser = useSelector(getUser);
  const [sendToast] = useToast();
  const { show: showConfirmation, modalContent: confirmationModal } =
    useConfirmation();

  const [searchQuery, setSearchQuery] = useState("");
  const [filters, setFilters] = useState(NO_FILTERS);
  const [isCreateModalOpen, setIsCreateModalOpen] = useState(false);

  const mockParam = new URLSearchParams(search).get("mock");
  const mockMode = MOCK_MODES.find((mode) => mode === mockParam);
  const {
    checks,
    isLoading,
    error,
    runningCheckIds,
    createCheck,
    updateCheck,
    runCheck,
    deleteCheck,
  } = useMockQualityChecks(mockMode);
  const hasError = error !== undefined;

  const filteredChecks = useMemo(
    () => checks.filter((check) => matchesFilters(check, filters)),
    [checks, filters],
  );
  const columns = useMemo(() => getQualityCheckColumns(), []);

  const openCheck = useCallback(
    (checkId: QualityCheckId) => navigate(qualityCheck(checkId, search)),
    [navigate, search],
  );

  const handleRowActivate = useCallback(
    (row: Row<QualityCheck>) => openCheck(row.original.id),
    [openCheck],
  );

  const treeTableInstance = useTreeTableInstance({
    data: filteredChecks,
    columns,
    getNodeId,
    globalFilter: searchQuery,
    onGlobalFilterChange: setSearchQuery,
    globalFilterFn,
    onRowActivate: handleRowActivate,
    selectedRowId:
      selectedCheckId === undefined ? null : String(selectedCheckId),
  });

  const selectedCheck = checks.find((check) => check.id === selectedCheckId);
  const { previousCheckId, nextCheckId } = getAdjacentCheckIds(
    treeTableInstance.rows.map((row) => row.original.id),
    selectedCheckId,
  );
  const isSidesheetOpen =
    selectedCheckId !== undefined && !isLoading && !hasError;

  const closeSidesheet = () => navigate(qualityCheckList(search));

  const showFailure = (error: unknown, fallbackMessage: string) =>
    sendToast({
      message: getErrorMessage(error, fallbackMessage),
      variant: "negative",
    });

  const handleCreate = (check: NewQualityCheck) =>
    createCheck({
      ...check,
      owner: currentUser && {
        id: currentUser.id,
        common_name: currentUser.common_name,
        email: currentUser.email,
      },
    });

  const handleRun = (check: QualityCheck) =>
    runCheck(check.id).catch((error: unknown) =>
      showFailure(error, t`Couldn't run the quality check`),
    );

  const handleUpdate = (
    check: QualityCheck,
    request: UpdateQualityCheckRequest,
  ) =>
    updateCheck(check.id, request).then(
      () => sendToast({ message: t`Quality check updated` }),
      (error: unknown) =>
        showFailure(error, t`Couldn't update the quality check`),
    );

  const handleCopyLink = async (check: QualityCheck) => {
    const url = `${window.location.origin}${qualityCheck(check.id)}`;
    await navigator.clipboard.writeText(url);
    sendToast({ message: t`Link copied to clipboard` });
  };

  const handleDelete = (check: QualityCheck) =>
    showConfirmation({
      title: t`Delete this quality check?`,
      message: t`Its run history will be deleted too. This can't be undone.`,
      confirmButtonText: t`Delete`,
      onConfirm: () => {
        // Closed first, so the sheet never shows a check that's already gone.
        closeSidesheet();
        deleteCheck(check.id).catch((error: unknown) =>
          showFailure(error, t`Couldn't delete the quality check`),
        );
      },
    });

  const emptyState =
    checks.length === 0 ? (
      <ListEmptyState
        label={t`No quality checks yet`}
        description={t`Create a quality check to catch missing, duplicate, or stale data in a table.`}
      />
    ) : (
      <ListEmptyState label={t`No quality checks found`} />
    );

  const page = (
    <PageContainer
      gap={0}
      // An undefined prop would override the container's own value, so pass these only when they're set
      {...(isRomansVersion
        ? {
            flex: 1,
            h: "auto",
            mih: 0,
            px: PROTOTYPE_PAGE_PADDING_X,
            pt: PROTOTYPE_PAGE_PADDING_TOP,
          }
        : {})}
    >
      {!isRomansVersion && (
        <PaneHeader
          breadcrumbs={
            <DataStudioBreadcrumbs role="heading">{t`Quality checks`}</DataStudioBreadcrumbs>
          }
        />
      )}
      <Stack
        className={isRomansVersion ? S.contentWithShadow : S.content}
        {...(isRomansVersion ? { gap: "xxl", flex: 1 } : {})}
      >
        {isRomansVersion ? (
          <PrototypePageHeader title={t`Quality checks`}>
            <TextInput
              w={PROTOTYPE_SEARCH_WIDTH}
              bdrs="sm"
              aria-label={t`Search`}
              placeholder={t`Search`}
              leftSection={<Icon name="search" />}
              value={searchQuery}
              onChange={(event) => setSearchQuery(event.target.value)}
            />
            <QualityCheckFilterPopover
              filters={filters}
              onChange={setFilters}
            />
            <Button
              leftSection={<Icon name="add" />}
              onClick={() => setIsCreateModalOpen(true)}
            >{t`New`}</Button>
          </PrototypePageHeader>
        ) : (
          <Flex gap="lg">
            <TextInput
              flex="1"
              bdrs="sm"
              aria-label={t`Search`}
              placeholder={t`Search by name or table...`}
              leftSection={<Icon name="search" />}
              value={searchQuery}
              onChange={(event) => setSearchQuery(event.target.value)}
            />
            <QualityCheckFilterPopover
              filters={filters}
              onChange={setFilters}
            />
            <Button
              leftSection={<Icon name="add" />}
              onClick={() => setIsCreateModalOpen(true)}
            >{t`New`}</Button>
          </Flex>
        )}

        {hasError && (
          <Card {...tableCardProps} p="xl">
            <LoadingAndErrorWrapper error={error} />
          </Card>
        )}
        {!hasError && (
          <Card {...tableCardProps} p={0}>
            <PrototypeSkeletonCrossfade
              isLoading={isLoading}
              skeleton={
                <TreeTableSkeleton
                  columnWidths={SKELETON_COLUMN_WIDTHS}
                  variant={isRomansVersion ? "spacious" : "default"}
                />
              }
            >
              <TreeTable
                instance={treeTableInstance}
                hierarchical={false}
                ariaLabel={t`Quality checks`}
                withScrollArea={isRomansVersion}
                headerVariant={isRomansVersion ? "subtle" : "pill"}
                rowVariant={isRomansVersion ? "spacious" : "default"}
                emptyState={emptyState}
                onRowClick={handleRowActivate}
              />
            </PrototypeSkeletonCrossfade>
          </Card>
        )}
      </Stack>

      {isSidesheetOpen && (
        <QualityCheckSidesheet
          check={selectedCheck}
          isRunning={
            selectedCheck !== undefined && runningCheckIds.has(selectedCheck.id)
          }
          isDialogOpen={confirmationModal !== null}
          previousCheckId={previousCheckId}
          nextCheckId={nextCheckId}
          onNavigate={openCheck}
          onRun={handleRun}
          onUpdate={handleUpdate}
          onCopyLink={handleCopyLink}
          onDelete={handleDelete}
          onClose={closeSidesheet}
        />
      )}

      {isCreateModalOpen && (
        <CreateQualityCheckModal
          // PROTOTYPE: mocked
          tables={MOCK_TABLES}
          onCreate={handleCreate}
          onClose={() => setIsCreateModalOpen(false)}
        />
      )}

      {confirmationModal}
    </PageContainer>
  );

  if (!isRomansVersion) {
    return page;
  }

  return (
    <Flex direction="column" h="100%" bg="background_page-secondary">
      <PrototypeTopBar />
      {page}
    </Flex>
  );
}
