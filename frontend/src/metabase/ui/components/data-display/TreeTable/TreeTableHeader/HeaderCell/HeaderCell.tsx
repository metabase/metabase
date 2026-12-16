import { memo } from "react";

import { Ellipsified, Flex, Icon, SortableHeaderPill } from "metabase/ui";

import type { TreeTableHeaderVariant } from "../../types";

import S from "./HeaderCell.module.css";

interface HeaderCellProps {
  name: string;
  sort?: "asc" | "desc";
  variant: TreeTableHeaderVariant;
}

export const HeaderCell = memo(function HeaderCell({
  name,
  sort,
  variant,
}: HeaderCellProps) {
  if (variant === "pill") {
    return <SortableHeaderPill name={name} sort={sort} />;
  }

  if (variant === "subtle") {
    return (
      <div className={S.subtlePill}>
        <Ellipsified tooltip={name}>{name}</Ellipsified>
        {sort && (
          <Icon
            className={S.sortIcon}
            name={sort === "asc" ? "chevronup" : "chevrondown"}
            size={10}
            data-testid="header-sort-indicator"
          />
        )}
      </div>
    );
  }

  return (
    <Flex
      component="span"
      align="center"
      gap="0.25rem"
      fz="0.75rem"
      fw={700}
      c="text-secondary"
    >
      {name}
      {sort && (
        <Icon name={sort === "asc" ? "chevronup" : "chevrondown"} size={10} />
      )}
    </Flex>
  );
});
