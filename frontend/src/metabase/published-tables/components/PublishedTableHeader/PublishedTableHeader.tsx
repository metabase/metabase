import cx from "classnames";
import type { ReactNode } from "react";
import { t } from "ttag";

import { ForwardRefLink, Link } from "metabase/common/components/Link";
import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { useCollectionPath } from "metabase/common/data-studio/hooks/use-collection-path/useCollectionPath";
import CS from "metabase/css/core/index.css";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import {
  Breadcrumbs,
  Button,
  FixedSizeIcon,
  Flex,
  Group,
  Icon,
  Stack,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Table } from "metabase-types/api";

import {
  type PublishedTableTab,
  usePublishedTableLocation,
} from "../../hooks/use-published-table-location";

interface PublishedTableHeaderProps {
  table: Table;
  tab: PublishedTableTab;
  /** Shown to the left of the Explore button. */
  actions?: ReactNode;
  /**
   * The title sits right under the breadcrumbs, and the buttons move down to
   * the tabs' row. The tabs stay where they are in the usual layout.
   */
  isCompact?: boolean;
}

export function PublishedTableHeader({
  table,
  tab,
  actions,
  isCompact = false,
}: PublishedTableHeaderProps) {
  const { basePath, search } = usePublishedTableLocation();

  // The tabs of the table in Data Studio, in the same order.
  const tabs: PillTab[] = [
    {
      label: t`Overview`,
      to: `${basePath}${search}`,
      isSelected: tab === "overview",
    },
    {
      label: t`Fields`,
      to: `${basePath}/fields${search}`,
      isSelected: tab === "fields",
    },
    {
      label: t`Segments`,
      to: `${basePath}/segments${search}`,
      isSelected: tab === "segments",
    },
    {
      label: t`Measures`,
      to: `${basePath}/measures${search}`,
      isSelected: tab === "measures",
    },
  ];
  if (PLUGIN_DEPENDENCIES.isEnabled) {
    tabs.push({
      label: t`Dependencies`,
      to: `${basePath}/dependencies${search}`,
      isSelected: tab === "dependencies",
    });
  }

  const exploreButton = (
    <Button
      component={ForwardRefLink}
      to={Urls.tableRowsQuery(table.db_id, table.id)}
      leftSection={<Icon name="click" />}
      data-testid="explore-link"
    >
      {t`Explore`}
    </Button>
  );

  if (isCompact) {
    return (
      <Stack gap={0} pt="xxs" data-testid="published-table-header">
        {/* The same rows and sizes as PaneHeader, with the space between the
            breadcrumbs and the title moved to below the title. */}
        <Flex mt="lg" w="100%" h="xxl">
          <TableBreadcrumbs table={table} />
        </Flex>
        <Group align="center" gap="sm" wrap="nowrap" mt="xs">
          <FixedSizeIcon name="table" c="core-brand" size={20} />
          <PanelHeaderTitle>{table.display_name}</PanelHeaderTitle>
        </Group>
        <Group
          justify="space-between"
          align="center"
          wrap="nowrap"
          gap="sm"
          mt="calc(var(--mantine-spacing-xl) + var(--mantine-spacing-lg) - var(--mantine-spacing-xs))"
        >
          <PillTabNavigation tabs={tabs} />
          {/* The buttons are taller than the tabs. A box of no height centers
              them on the tabs without moving anything. */}
          <Group gap="sm" wrap="nowrap" align="center" h={0}>
            {actions}
            {exploreButton}
          </Group>
        </Group>
      </Stack>
    );
  }

  return (
    <PaneHeader
      data-testid="published-table-header"
      showAppSwitcher={false}
      icon="table"
      title={<PanelHeaderTitle>{table.display_name}</PanelHeaderTitle>}
      breadcrumbs={<TableBreadcrumbs table={table} />}
      tabs={<PillTabNavigation tabs={tabs} />}
      actions={
        // The buttons are taller than the title. A box of the title's height
        // centers them on it without growing the header.
        <Group
          gap="sm"
          wrap="nowrap"
          align="center"
          h="var(--mantine-h3-line-height)"
        >
          {actions}
          {exploreButton}
        </Group>
      }
    />
  );
}

function TableBreadcrumbs({ table }: { table: Table }) {
  const { path, isLoadingPath } = useCollectionPath({
    collectionId: table.collection?.id ?? null,
  });

  return (
    <Breadcrumbs
      separator={<Icon size={12} name="chevronright" />}
      fz="sm"
      c="text-secondary"
      className={cx({ [CS.hidden]: isLoadingPath })}
    >
      {path?.map((collection) => (
        <Link
          key={collection.id}
          to={Urls.collection({ id: collection.id, name: "" })}
        >
          {collection.name}
        </Link>
      ))}
    </Breadcrumbs>
  );
}
