import { useCallback, useState } from "react";
import { t } from "ttag";

import { ForwardRefLink } from "metabase/common/components/Link";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { PLUGIN_REMOTE_SYNC } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import {
  Button,
  Card,
  FixedSizeIcon,
  Flex,
  Icon,
  Menu,
  Stack,
  TextInput,
} from "metabase/ui";
import * as Urls from "metabase/urls";

import { HttpActionArchiveModal } from "../../components/HttpActionArchiveModal";
import {
  type HttpActionRow,
  HttpActionRowMenu,
  HttpActionTable,
  useHttpActionRows,
} from "../../components/HttpActionTable";
import { HttpActionsTabs } from "../../components/HttpActionsTabs";
import { ManagedInGitBanner } from "../../components/ManagedInGitBanner";
import { TemplatePickerModal } from "../../components/TemplatePickerModal";

export function HttpActionListPage() {
  usePageTitle(t`HTTP actions`);
  const [searchQuery, setSearchQuery] = useState("");
  const [archivingRow, setArchivingRow] = useState<HttpActionRow>();
  const isRemoteSyncReadOnly = useSelector(
    PLUGIN_REMOTE_SYNC.getIsCurrentWorktreeReadOnly,
  );
  const { rows, isLoading, error } = useHttpActionRows({ archived: false });

  const renderRowMenu = useCallback(
    (row: HttpActionRow) => (
      <HttpActionRowMenu name={row.name}>
        <Menu.Item
          leftSection={<FixedSizeIcon name="archive" />}
          onClick={() => setArchivingRow(row)}
        >
          {t`Archive`}
        </Menu.Item>
      </HttpActionRowMenu>
    ),
    [],
  );

  return (
    <PageContainer data-testid="http-actions-page" gap={0}>
      <PaneHeader
        breadcrumbs={
          <DataStudioBreadcrumbs>{t`HTTP actions`}</DataStudioBreadcrumbs>
        }
        tabs={<HttpActionsTabs />}
        mb="lg"
      />
      <Stack style={{ overflow: "hidden" }}>
        {isRemoteSyncReadOnly && <ManagedInGitBanner />}
        <Flex gap="sm">
          <TextInput
            placeholder={t`Search...`}
            leftSection={<Icon name="search" />}
            bdrs="sm"
            flex="1"
            value={searchQuery}
            onChange={(event) => setSearchQuery(event.target.value)}
          />
          {!isRemoteSyncReadOnly && <NewHttpActionMenu />}
          <HttpActionsSectionMenu />
        </Flex>
        <Card withBorder p={0}>
          <HttpActionTable
            rows={rows}
            isLoading={isLoading}
            error={error}
            searchQuery={searchQuery}
            emptyMessage={t`No HTTP actions yet`}
            renderRowMenu={isRemoteSyncReadOnly ? undefined : renderRowMenu}
            onSearchQueryChange={setSearchQuery}
          />
        </Card>
      </Stack>
      {archivingRow !== undefined && (
        <HttpActionArchiveModal
          action={archivingRow.action}
          change="archive"
          apps={archivingRow.apps}
          onClose={() => setArchivingRow(undefined)}
        />
      )}
    </PageContainer>
  );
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
            navigate(Urls.newDataStudioHttpActionFromTemplate(templateRef))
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
