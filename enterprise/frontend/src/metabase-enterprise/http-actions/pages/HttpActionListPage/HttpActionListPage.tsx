import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo, useState } from "react";
import { t } from "ttag";

import { ForwardRefLink, Link } from "metabase/common/components/Link";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { PLUGIN_REMOTE_SYNC } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import { Button, FixedSizeIcon, Icon, Menu } from "metabase/ui";
import * as Urls from "metabase/urls";
import {
  useListActionProvidersQuery,
  useListHttpActionsQuery,
} from "metabase-enterprise/api";

import {
  type HttpActionArchiveChange,
  HttpActionArchiveModal,
} from "../../components/HttpActionArchiveModal";
import {
  type HttpActionRow,
  getColumns,
  getRows,
} from "../../components/HttpActionTable";
import { HttpActionsSectionHeader } from "../../components/HttpActionsSectionHeader";
import { HttpListTable } from "../../components/HttpListTable";
import { ManagedInGitBanner } from "../../components/ManagedInGitBanner";
import { TemplatePickerModal } from "../../components/TemplatePickerModal";
import { useHttpActionUsages } from "../../hooks/use-http-action-usages";

const LIVE_ROW_CHANGES: HttpActionArchiveChange[] = ["archive"];
const ARCHIVED_ROW_CHANGES: HttpActionArchiveChange[] = ["restore", "delete"];

type RowChange = { row: HttpActionRow; change: HttpActionArchiveChange };

type HttpActionListPageProps = {
  /** Whether it lists the archived actions, to restore or delete, instead of the live ones. */
  archived?: boolean;
};

export function HttpActionListPage({
  archived = false,
}: HttpActionListPageProps) {
  usePageTitle(archived ? t`Archived HTTP actions` : t`HTTP actions`);
  const navigate = useNavigate();
  const [rowChange, setRowChange] = useState<RowChange>();
  const isRemoteSyncReadOnly = useSelector(
    PLUGIN_REMOTE_SYNC.getIsCurrentWorktreeReadOnly,
  );
  const actionsQuery = useListHttpActionsQuery({ archived });
  const providersQuery = useListActionProvidersQuery();
  const usagesQuery = useHttpActionUsages();

  const rows = useMemo(
    () =>
      getRows(
        actionsQuery.data ?? [],
        providersQuery.data ?? [],
        usagesQuery.usages,
      ),
    [actionsQuery.data, providersQuery.data, usagesQuery.usages],
  );
  const columns = useMemo(() => {
    const changes = archived ? ARCHIVED_ROW_CHANGES : LIVE_ROW_CHANGES;
    return getColumns({
      changes: isRemoteSyncReadOnly ? [] : changes,
      onChange: (row, change) => setRowChange({ row, change }),
    });
  }, [archived, isRemoteSyncReadOnly]);
  const handleRowActivate = useCallback(
    (row: Row<HttpActionRow>) =>
      navigate(Urls.dataStudioHttpAction(row.original.id)),
    [navigate],
  );

  return (
    <PageContainer
      data-testid={
        archived ? "archived-http-actions-page" : "http-actions-page"
      }
      gap={0}
    >
      {archived ? (
        <PaneHeader
          breadcrumbs={
            <DataStudioBreadcrumbs>
              <Link to={Urls.dataStudioHttpActions()}>{t`HTTP actions`}</Link>
              {t`Archived HTTP actions`}
            </DataStudioBreadcrumbs>
          }
        />
      ) : (
        <HttpActionsSectionHeader />
      )}
      <HttpListTable
        rows={rows}
        columns={columns}
        isLoading={
          actionsQuery.isLoading ||
          providersQuery.isLoading ||
          usagesQuery.isLoading
        }
        error={actionsQuery.error ?? providersQuery.error ?? usagesQuery.error}
        emptyMessage={
          archived ? t`No archived HTTP actions` : t`No HTTP actions yet`
        }
        notFoundMessage={t`No HTTP actions found`}
        skeletonColumnWidths={[0.2, 0.2, 0.25, 0.1, 0.15, 0.05]}
        banner={isRemoteSyncReadOnly && <ManagedInGitBanner />}
        toolbar={
          !archived && (
            <>
              {!isRemoteSyncReadOnly && <NewHttpActionMenu />}
              <HttpActionsSectionMenu />
            </>
          )
        }
        onRowActivate={handleRowActivate}
      />
      {rowChange !== undefined && (
        <HttpActionArchiveModal
          action={rowChange.row.action}
          change={rowChange.change}
          apps={rowChange.row.apps}
          onClose={() => setRowChange(undefined)}
        />
      )}
    </PageContainer>
  );
}

export function ArchivedHttpActionListPage() {
  return <HttpActionListPage archived />;
}

function NewHttpActionMenu() {
  const [isPickingTemplate, setIsPickingTemplate] = useState(false);
  const navigate = useNavigate();

  return (
    <>
      <Menu position="bottom-end">
        <Menu.Target>
          <Button leftSection={<Icon name="add" />}>{t`New`}</Button>
        </Menu.Target>
        <Menu.Dropdown>
          <Menu.Item
            component={ForwardRefLink}
            to={Urls.newDataStudioHttpAction()}
            leftSection={<FixedSizeIcon name="globe" />}
          >
            {t`HTTP request`}
          </Menu.Item>
          <Menu.Item
            leftSection={<FixedSizeIcon name="copy" />}
            onClick={() => setIsPickingTemplate(true)}
          >
            {t`From a template…`}
          </Menu.Item>
        </Menu.Dropdown>
      </Menu>
      {isPickingTemplate && (
        <TemplatePickerModal
          onSelect={(templateRef) =>
            navigate(Urls.newDataStudioHttpAction({ templateRef }))
          }
          onClose={() => setIsPickingTemplate(false)}
        />
      )}
    </>
  );
}

function HttpActionsSectionMenu() {
  return (
    <Menu position="bottom-end">
      <Menu.Target>
        <Button
          aria-label={t`HTTP action options`}
          leftSection={<Icon name="ellipsis" />}
        />
      </Menu.Target>
      <Menu.Dropdown>
        <Menu.Item
          component={ForwardRefLink}
          to={Urls.dataStudioArchivedHttpActions()}
          leftSection={<FixedSizeIcon name="view_archive" />}
        >
          {t`View archived HTTP actions`}
        </Menu.Item>
      </Menu.Dropdown>
    </Menu>
  );
}
