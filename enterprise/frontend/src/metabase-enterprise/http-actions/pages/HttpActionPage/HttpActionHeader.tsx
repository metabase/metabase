import { type ReactNode, useState } from "react";
import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { Alert, Button, Group, Icon, Menu, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import type {
  DataApp,
  HttpAction,
  WritebackActionId,
} from "metabase-types/api";

import {
  type HttpActionArchiveChange,
  HttpActionArchiveModal,
  getHttpActionChangeLabel,
} from "../../components/HttpActionArchiveModal";
import type { FormErrors } from "../../components/HttpActionForm";

import {
  type HttpActionPageTab,
  getHttpActionPageTabLabel,
  getHttpActionPageTabUrl,
  hasHttpActionPageTabErrors,
} from "./tabs";

type HttpActionHeaderProps = {
  /** Undefined for a new action. */
  actionId: WritebackActionId | undefined;
  /** The template of a new action from one, `provider/template`. */
  templateRef?: string;
  breadcrumb: string;
  title: ReactNode;
  tabs: readonly HttpActionPageTab[];
  errors?: FormErrors;
  /** The number of apps that list the action, shown on its Used by tab. */
  appCount?: number;
  menu?: ReactNode;
  actions?: ReactNode;
};

export function HttpActionHeader({
  actionId,
  templateRef,
  breadcrumb,
  title,
  tabs,
  errors = {},
  appCount,
  menu,
  actions,
}: HttpActionHeaderProps) {
  const pillTabs = tabs.map(
    (tab): PillTab => ({
      label: getHttpActionPageTabLabel(tab),
      to: getHttpActionPageTabUrl(actionId, tab, templateRef),
      icon: hasHttpActionPageTabErrors(tab, errors) ? "warning" : undefined,
      count:
        tab === "used-by" && appCount !== undefined
          ? { status: "loaded", value: appCount }
          : undefined,
    }),
  );

  return (
    <PaneHeader
      title={title}
      icon="globe"
      menu={menu}
      tabs={<PillTabNavigation tabs={pillTabs} />}
      actions={actions}
      breadcrumbs={
        <DataStudioBreadcrumbs>
          <Link to={Urls.dataStudioHttpActions()}>{t`HTTP actions`}</Link>
          {breadcrumb}
        </DataStudioBreadcrumbs>
      }
      data-testid="http-action-header"
    />
  );
}

type HttpActionMoreMenuProps = {
  onArchive: () => void;
};

export function HttpActionMoreMenu({ onArchive }: HttpActionMoreMenuProps) {
  const { icon, label } = getHttpActionChangeLabel("archive");
  return (
    <Menu position="bottom-start">
      <Menu.Target>
        <MoreMenuButton aria-label={t`Action options`} />
      </Menu.Target>
      <Menu.Dropdown>
        <Menu.Item leftSection={<Icon name={icon} />} onClick={onArchive}>
          {label}
        </Menu.Item>
      </Menu.Dropdown>
    </Menu>
  );
}

type HttpActionArchivedBannerProps = {
  canChange: boolean;
  onChange: (change: Exclude<HttpActionArchiveChange, "archive">) => void;
};

export function HttpActionArchivedBanner({
  canChange,
  onChange,
}: HttpActionArchivedBannerProps) {
  return (
    <Alert
      variant="light"
      color="warning"
      icon={<Icon name="archive" />}
      title={t`This HTTP action is archived`}
    >
      <Stack gap="sm">
        <Text>{t`Apps can't run it until it's restored.`}</Text>
        {canChange && (
          <Group gap="sm">
            <Button onClick={() => onChange("restore")}>
              {getHttpActionChangeLabel("restore").label}
            </Button>
            <Button color="negative" onClick={() => onChange("delete")}>
              {getHttpActionChangeLabel("delete").label}
            </Button>
          </Group>
        )}
      </Stack>
    </Alert>
  );
}

type UseHttpActionArchiveModalOpts = {
  action: HttpAction | undefined;
  /** The apps the change affects, which the confirmation lists. */
  apps: DataApp[];
  hasUnsavedChanges?: boolean;
  onSuccess: (change: HttpActionArchiveChange) => void;
};

/** The archive, restore and delete confirmation of `action`, and a function that opens it. */
export function useHttpActionArchiveModal({
  action,
  apps,
  hasUnsavedChanges,
  onSuccess,
}: UseHttpActionArchiveModalOpts) {
  const [change, setChange] = useState<HttpActionArchiveChange>();
  const archiveModal = action !== undefined && change !== undefined && (
    <HttpActionArchiveModal
      action={action}
      change={change}
      apps={apps}
      hasUnsavedChanges={hasUnsavedChanges}
      onSuccess={() => onSuccess(change)}
      onClose={() => setChange(undefined)}
    />
  );

  return { openArchiveModal: setChange, archiveModal };
}
