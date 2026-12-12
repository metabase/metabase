import type { MouseEvent, ReactNode } from "react";
import { t } from "ttag";

import { MoreMenuButton } from "metabase/common/data-studio/components/MoreMenuButton";
import { Menu, type TreeNodeData, type TreeTableColumnDef } from "metabase/ui";

type HttpListRowMenuProps = {
  /** The row's name, which labels the menu button. */
  name: string;
  children: ReactNode;
};

// The dropdown is portaled, but React still bubbles its clicks to the row, which opens the action.
const stopRowClick = (event: MouseEvent) => event.stopPropagation();

/** The menu of a list row, whose clicks don't reach the row. */
function HttpListRowMenu({ name, children }: HttpListRowMenuProps) {
  return (
    <Menu position="bottom-end">
      <Menu.Target>
        <MoreMenuButton
          aria-label={t`${name} options`}
          ml="auto"
          onClick={stopRowClick}
        />
      </Menu.Target>
      <Menu.Dropdown onClick={stopRowClick}>{children}</Menu.Dropdown>
    </Menu>
  );
}

/**
 * The column of each row's menu, at the end of the row, with the items `renderItems` gives. A row it gives `undefined`
 * has no menu.
 */
export function getRowMenuColumn<TData extends TreeNodeData & { name: string }>(
  renderItems: (row: TData) => ReactNode,
): TreeTableColumnDef<TData> {
  return {
    id: "menu",
    header: "",
    width: 48,
    cell: ({ row }) => {
      const items = renderItems(row.original);
      return items === undefined ? null : (
        <HttpListRowMenu name={row.original.name}>{items}</HttpListRowMenu>
      );
    },
  };
}
