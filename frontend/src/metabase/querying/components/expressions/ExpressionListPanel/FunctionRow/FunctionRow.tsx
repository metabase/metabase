import cx from "classnames";

import { Box, Icon, NavLink } from "metabase/ui";

import type { FunctionRowItem } from "../utils";

import S from "./FunctionRow.module.css";

type FunctionRowProps = {
  row: FunctionRowItem;
  onOpen: (row: FunctionRowItem) => void;
};

/** Unsupported functions stay clickable, because their details say why they are unsupported. */
export function FunctionRow({ row, onOpen }: FunctionRowProps) {
  return (
    <NavLink
      component="button"
      type="button"
      variant="secondary"
      className={cx(S.root, { [S.unsupported]: !row.isSupported })}
      classNames={{
        section: S.section,
        label: S.label,
        description: S.description,
      }}
      label={
        <>
          {row.displayName}
          {row.matchedAlias !== undefined && (
            <Box
              component="span"
              className={S.alias}
              ml="auto"
              pl="sm"
              fz="0.75rem"
              c="text-secondary"
            >
              {row.matchedAlias}
            </Box>
          )}
        </>
      }
      description={row.summary}
      leftSection={<Icon name={row.icon} />}
      rightSection={<Icon name="chevronright" />}
      data-testid="expression-list-function"
      onClick={() => onOpen(row)}
    />
  );
}
