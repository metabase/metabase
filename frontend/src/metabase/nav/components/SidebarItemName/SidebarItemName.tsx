import cx from "classnames";

import { TreeNode } from "metabase/common/components/tree/TreeNode";
import CS from "metabase/css/core/index.css";

import { isLongSidebarItemName } from "../../utils";

type SidebarItemNameProps = {
  children: string;
  className?: string;
};

export function SidebarItemName({
  children: itemName,
  className,
}: SidebarItemNameProps) {
  const isLongName = isLongSidebarItemName(itemName);

  return (
    <TreeNode.NameContainer
      className={cx(
        isLongName && [CS.textNoWrap, CS.overflowHidden, CS.textEllipsis],
        className,
      )}
      miw={isLongName ? 0 : undefined}
    >
      {itemName}
    </TreeNode.NameContainer>
  );
}
