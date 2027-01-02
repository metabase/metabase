import { c, t } from "ttag";

import {
  AdminDataTable,
  type AdminDataTableColumn,
} from "metabase/admin/components/AdminDataTable";
import { ActionIcon, Checkbox, Group, Icon, Text, Tooltip } from "metabase/ui";
import type { MetabotToolInfo, Tenant } from "metabase-types/api";

import { useTenantTools } from "./useTenantTools";

const INFO_ICON_SIZE = 14;
const TOOLTIP_MAX_WIDTH = 320;

type TenantToolsTableProps = { tenant: Tenant };

/** The Metabot tools of one tenant, each with a checkbox that saves at once. */
export function TenantToolsTable({ tenant }: TenantToolsTableProps) {
  const { tools, disabledTools, setDisabledTools, isSaving, isLoading, error } =
    useTenantTools(tenant);

  const handleAllowedChange = (toolName: string, isAllowed: boolean) =>
    setDisabledTools(
      isAllowed
        ? disabledTools.filter((name) => name !== toolName)
        : [...disabledTools, toolName],
    );

  const columns: AdminDataTableColumn<MetabotToolInfo>[] = [
    {
      key: "tool",
      title: t`Tool`,
      render: (tool) => <ToolName tool={tool} />,
    },
    {
      key: "allowed",
      title: t`Allowed`,
      render: (tool) => (
        <Checkbox
          aria-label={c("{0} is the name of a tool, {1} of a tenant")
            .t`Allow ${tool.name} for ${tenant.name}`}
          checked={!disabledTools.includes(tool.name)}
          onChange={(event) =>
            handleAllowedChange(tool.name, event.currentTarget.checked)
          }
          // the list is saved as a whole, so a second change must wait for the first
          disabled={isSaving}
        />
      ),
    },
  ];

  return (
    <AdminDataTable
      columns={columns}
      // no rows until the settings are there too, or every tool would look allowed
      rows={isLoading ? [] : (tools ?? [])}
      getRowKey={(tool) => tool.name}
      loading={isLoading}
      error={error}
    />
  );
}

type ToolNameProps = { tool: MetabotToolInfo };

function ToolName({ tool }: ToolNameProps) {
  return (
    <Group gap="sm" wrap="nowrap">
      <Text>{tool.name}</Text>
      <Tooltip
        label={tool.description}
        multiline
        maw={TOOLTIP_MAX_WIDTH}
        position="right"
      >
        <ActionIcon
          variant="subtle"
          size="xs"
          c="text-secondary"
          aria-label={c("{0} is the name of a tool").t`About ${tool.name}`}
        >
          <Icon name="info" size={INFO_ICON_SIZE} />
        </ActionIcon>
      </Tooltip>
    </Group>
  );
}
