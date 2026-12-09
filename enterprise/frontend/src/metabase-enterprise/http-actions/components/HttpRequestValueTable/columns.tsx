import type { MouseEvent } from "react";
import { t } from "ttag";

import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import {
  Ellipsified,
  FixedSizeIcon,
  Group,
  Menu,
  Stack,
  Text,
  type TreeTableColumnDef,
} from "metabase/ui";
import type { HttpServiceId } from "metabase-types/api";

import {
  type HttpRequestValueKind,
  type HttpRequestValueRow,
  getHttpRequestValueCopy,
  getHttpRequestValueUrls,
} from "./utils";

export function getNameColumn<Stored>(
  kind: HttpRequestValueKind,
): TreeTableColumnDef<HttpRequestValueRow<Stored>> {
  return {
    id: "name",
    accessorKey: "name",
    header: t`Name`,
    minWidth: 200,
    cell: ({ row }) => {
      const { name, caseClashName } = row.original;
      return (
        <Stack gap={0} miw={0}>
          <Ellipsified lh="1rem">{name}</Ellipsified>
          {kind === "variable" && (
            <Text size="sm" c="text-secondary">
              {t`Use it as {{variables.${name}}}`}
            </Text>
          )}
          {caseClashName !== undefined && (
            // one line, since rows have a fixed height; the tooltip shows the whole message
            <Group gap="xs" wrap="nowrap">
              <FixedSizeIcon name="warning" c="feedback-warning" size={12} />
              <Ellipsified fz="sm" lh="sm" c="text-secondary">
                {getHttpRequestValueCopy(kind).getCaseClashMessage(
                  name,
                  caseClashName,
                )}
              </Ellipsified>
            </Group>
          )}
        </Stack>
      );
    },
  };
}

/**
 * The page a row opens: a stored value's own, set or not, or the one that creates a value of a name alone. A name that
 * clashes with a stored one has none, as names are unique ignoring case and it can't be created.
 */
export function getRowUrl<Stored extends { id: number }>(
  kind: HttpRequestValueKind,
  serviceId: HttpServiceId,
  { name, stored, caseClashName }: HttpRequestValueRow<Stored>,
): string | undefined {
  const urls = getHttpRequestValueUrls(kind, serviceId);
  if (stored !== undefined) {
    return urls.page(stored.id);
  }
  return caseClashName === undefined ? urls.create(name) : undefined;
}

// The dropdown is portaled, but React still bubbles its clicks to the row, which opens the value's page.
const stopRowClick = (event: MouseEvent) => event.stopPropagation();

/** The column of the menu that deletes a set value; other rows have none. */
export function getActionsColumn<Stored extends { id: number }>(
  onDelete: (stored: Stored) => void,
): TreeTableColumnDef<HttpRequestValueRow<Stored>> {
  return {
    id: "menu",
    header: "",
    width: 48,
    cell: ({ row }) => {
      const { name, stored, isSet } = row.original;
      if (stored === undefined || !isSet) {
        return null;
      }
      return (
        <Menu position="bottom-end">
          <Menu.Target>
            <MoreMenuButton
              aria-label={t`${name} options`}
              ml="auto"
              onClick={stopRowClick}
            />
          </Menu.Target>
          <Menu.Dropdown onClick={stopRowClick}>
            <Menu.Item
              leftSection={<FixedSizeIcon name="trash" />}
              onClick={() => onDelete(stored)}
            >
              {t`Delete`}
            </Menu.Item>
          </Menu.Dropdown>
        </Menu>
      );
    },
  };
}
