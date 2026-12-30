import type { ReactNode } from "react";

import { Flex } from "metabase/ui";

type AdminNavListItemProps = {
  path: string;
  currentPath: string;
  children?: ReactNode;
};

export function AdminNavListItem({
  path,
  currentPath,
  children,
}: AdminNavListItemProps) {
  return (
    <Flex
      component="li"
      display="inline-flex"
      justify="center"
      miw={currentPath.startsWith(path) ? "fit-content" : 0}
      style={{ whiteSpace: "nowrap" }}
    >
      {children}
    </Flex>
  );
}
