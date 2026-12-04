import { useCallback, useState } from "react";
import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { PLUGIN_REMOTE_SYNC } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { Card, FixedSizeIcon, Icon, Menu, Stack, TextInput } from "metabase/ui";
import * as Urls from "metabase/urls";

import {
  type HttpActionArchiveChange,
  HttpActionArchiveModal,
} from "../../components/HttpActionArchiveModal";
import {
  type HttpActionRow,
  HttpActionRowMenu,
  HttpActionTable,
  useHttpActionRows,
} from "../../components/HttpActionTable";
import { ManagedInGitBanner } from "../../components/ManagedInGitBanner";

type ArchivedRowChange = {
  row: HttpActionRow;
  change: Exclude<HttpActionArchiveChange, "archive">;
};

export function ArchivedHttpActionListPage() {
  usePageTitle(t`Archived HTTP actions`);
  const [searchQuery, setSearchQuery] = useState("");
  const [rowChange, setRowChange] = useState<ArchivedRowChange>();
  const isRemoteSyncReadOnly = useSelector(
    PLUGIN_REMOTE_SYNC.getIsCurrentWorktreeReadOnly,
  );
  const { rows, isLoading, error } = useHttpActionRows({ archived: true });

  const renderRowMenu = useCallback(
    (row: HttpActionRow) => (
      <HttpActionRowMenu name={row.name}>
        <Menu.Item
          leftSection={<FixedSizeIcon name="unarchive" />}
          onClick={() => setRowChange({ row, change: "restore" })}
        >
          {t`Restore`}
        </Menu.Item>
        <Menu.Item
          leftSection={<FixedSizeIcon name="trash" />}
          onClick={() => setRowChange({ row, change: "delete" })}
        >
          {t`Delete permanently`}
        </Menu.Item>
      </HttpActionRowMenu>
    ),
    [],
  );

  return (
    <PageContainer data-testid="archived-http-actions-page" gap={0}>
      <PaneHeader
        breadcrumbs={
          <DataStudioBreadcrumbs>
            <Link to={Urls.dataStudioHttpActions()}>{t`HTTP actions`}</Link>
            {t`Archived HTTP actions`}
          </DataStudioBreadcrumbs>
        }
      />
      <Stack style={{ overflow: "hidden" }}>
        {isRemoteSyncReadOnly && <ManagedInGitBanner />}
        <TextInput
          placeholder={t`Search...`}
          leftSection={<Icon name="search" />}
          bdrs="sm"
          value={searchQuery}
          onChange={(event) => setSearchQuery(event.target.value)}
        />
        <Card withBorder p={0}>
          <HttpActionTable
            rows={rows}
            isLoading={isLoading}
            error={error}
            searchQuery={searchQuery}
            emptyMessage={t`No archived HTTP actions`}
            renderRowMenu={isRemoteSyncReadOnly ? undefined : renderRowMenu}
            onSearchQueryChange={setSearchQuery}
          />
        </Card>
      </Stack>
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
