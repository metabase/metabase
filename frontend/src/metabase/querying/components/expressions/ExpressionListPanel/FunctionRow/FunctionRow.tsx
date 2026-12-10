import cx from "classnames";

import { Icon, NavLink } from "metabase/ui";

import type { FunctionRowItem } from "../utils";

import S from "./FunctionRow.module.css";

type FunctionRowProps = {
  row: FunctionRowItem;
  onOpen: (row: FunctionRowItem) => void;
};

/** A function with its summary. Unsupported functions stay clickable, as their details say why. */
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
          {row.matchedAlias != null && (
            <span className={S.alias}>{row.matchedAlias}</span>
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
