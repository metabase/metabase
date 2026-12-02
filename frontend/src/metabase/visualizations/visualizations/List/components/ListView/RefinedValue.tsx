import type { ReactNode } from "react";

import { Box, Flex, Icon, Pill } from "metabase/ui";
import { TYPE } from "metabase-lib/v1/types/constants";
import { isBoolean, isFK, isPK } from "metabase-lib/v1/types/utils/isa";
import type { DatasetColumn, RowValue } from "metabase-types/api";

import { getCategoryColor } from "./styling";

/**
 * PROTOTYPE: how the refined table draws booleans, IDs and categories: as a
 * Pill with a mark before the value. Null for every other column, which keeps
 * the List's usual look.
 */
export function getRefinedValue(
  column: DatasetColumn,
  rawValue: RowValue,
  value: ReactNode,
): ReactNode | null {
  if (isBoolean(column)) {
    // Some databases have no boolean type and keep 1 and 0.
    const isTrue = rawValue === true || rawValue === 1;
    return (
      <ValuePill mark={<Icon name={isTrue ? "check" : "close"} size={12} />}>
        {value}
      </ValuePill>
    );
  }

  if ((isPK(column) || isFK(column)) && !column.remapped_to_column) {
    return (
      <ValuePill mark={<Icon name="label" size={16} c="icon-secondary" />}>
        {value}
      </ValuePill>
    );
  }

  if (column.semantic_type === TYPE.Category) {
    return (
      <ValuePill
        mark={
          <Box
            w="0.5rem"
            h="0.5rem"
            style={{
              flexShrink: 0,
              borderRadius: "50%",
              backgroundColor: getCategoryColor(rawValue, column.name),
            }}
          />
        }
      >
        {value}
      </ValuePill>
    );
  }

  return null;
}

/**
 * `data-list-accent` marks a value that brings its own look, so a table that
 * restyles its cells leaves it alone.
 */
function ValuePill({
  mark,
  children,
}: {
  mark: ReactNode;
  children: ReactNode;
}) {
  return (
    <Pill
      data-list-accent
      size="sm"
      maw="100%"
      style={{ justifySelf: "start" }}
    >
      <Flex align="center" gap="xs" miw={0}>
        {mark}
        {children}
      </Flex>
    </Pill>
  );
}
