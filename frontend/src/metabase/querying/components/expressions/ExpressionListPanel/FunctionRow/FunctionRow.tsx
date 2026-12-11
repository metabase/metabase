import cx from "classnames";
import { t } from "ttag";

import visuallyHidden from "metabase/css/core/visually-hidden.module.css";
import { Box, Icon, NavLink } from "metabase/ui";

import { UnsupportedTooltip } from "../UnsupportedTooltip";
import type { FunctionRowItem } from "../utils";

import S from "./FunctionRow.module.css";

type FunctionRowProps = {
  row: FunctionRowItem;
  onOpen: (row: FunctionRowItem) => void;
};

/** Unsupported functions stay clickable, because their details say why they are unsupported. */
export function FunctionRow({ row, onOpen }: FunctionRowProps) {
  const link = (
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
          {!row.isSupported && (
            <Box component="span" className={visuallyHidden.visuallyHidden}>
              {t`Not supported for this database`}
            </Box>
          )}
          {row.matchedAlias !== undefined && (
            <Box
              component="span"
              className={S.alias}
              ml="auto"
              pl="sm"
              fz="sm"
              c="text-secondary"
            >
              {row.matchedAlias}
            </Box>
          )}
        </>
      }
      description={row.summary}
      leftSection={<Icon name={row.icon} aria-hidden />}
      rightSection={<Icon name="chevronright" aria-hidden />}
      data-testid="expression-list-function"
      onClick={() => onOpen(row)}
    />
  );

  if (row.isSupported) {
    return link;
  }
  return <UnsupportedTooltip>{link}</UnsupportedTooltip>;
}
