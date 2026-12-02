import { type ReactNode, type RefObject, useRef, useState } from "react";
import { c, msgid, ngettext, t } from "ttag";

import { ActionIcon, Flex, Icon, Indicator, Tooltip } from "metabase/ui";
import { SAVING_DOM_IMAGE_HIDDEN_CLASS } from "metabase/visualizations/lib/save-chart-image";
import type { UiParameter } from "metabase-lib/v1/parameters/types";
import { parameterHasNoDisplayValue } from "metabase-lib/v1/parameters/utils/parameter-values";
import type { ParameterId } from "metabase-types/api";

import S from "./CollapsibleParametersRow.module.css";
import { type ListItemWidths, useListItemWidths } from "./use-list-item-widths";
import { getCollapsedRowItemIndexes } from "./utils";

interface CollapsibleParametersListProps {
  listRef: RefObject<HTMLDivElement | null>;
  listClassName: string;
  hiddenParameterIds: ParameterId[] | undefined;
}

interface CollapsibleParametersRowProps {
  /** The list's filters, in its order */
  parameters: UiParameter[];
  children: (listProps: CollapsibleParametersListProps) => ReactNode;
}

/** Filters with a toggle that collapses them to one row, favouring ones with values */
export function CollapsibleParametersRow({
  parameters,
  children,
}: CollapsibleParametersRowProps) {
  const listRef = useRef<HTMLDivElement>(null);
  const [isCollapsed, setIsCollapsed] = useState(false);
  const listItemWidths = useListItemWidths({
    listRef,
    itemCount: parameters.length,
  });
  const overflowParameters = getOverflowParameters(parameters, listItemWidths);

  return (
    <Flex w="100%" align="flex-start" gap="sm">
      {children({
        listRef,
        listClassName: S.list,
        hiddenParameterIds: isCollapsed
          ? overflowParameters.map((parameter) => parameter.id)
          : undefined,
      })}
      {overflowParameters.length > 0 && (
        <OverflowToggle
          isCollapsed={isCollapsed}
          overflowParameters={overflowParameters}
          onToggle={() => setIsCollapsed((collapsed) => !collapsed)}
        />
      )}
    </Flex>
  );
}

interface OverflowToggleProps {
  isCollapsed: boolean;
  overflowParameters: UiParameter[];
  onToggle: () => void;
}

function OverflowToggle({
  isCollapsed,
  overflowParameters,
  onToggle,
}: OverflowToggleProps) {
  const activeCount = overflowParameters.filter(hasValue).length;
  const label = getOverflowToggleLabel({
    isCollapsed,
    hiddenCount: overflowParameters.length,
    activeCount,
  });

  return (
    <Indicator
      // Keeps its space, so exports keep the layout they measured
      className={SAVING_DOM_IMAGE_HIDDEN_CLASS}
      size={8}
      offset={7}
      disabled={!isCollapsed || activeCount === 0}
    >
      <Tooltip label={label}>
        <ActionIcon
          variant="subtle"
          aria-label={label}
          aria-expanded={!isCollapsed}
          onClick={onToggle}
        >
          <Icon name={isCollapsed ? "chevrondown" : "chevronup"} />
        </ActionIcon>
      </Tooltip>
    </Indicator>
  );
}

function getOverflowToggleLabel({
  isCollapsed,
  hiddenCount,
  activeCount,
}: {
  isCollapsed: boolean;
  hiddenCount: number;
  activeCount: number;
}) {
  if (!isCollapsed) {
    return t`Show fewer filters`;
  }
  if (activeCount > 0) {
    // Its own plural form, independent of the hidden count
    const activeLabel = c(
      "{0} is how many of the hidden filters have a value",
    ).ngettext(
      msgid`${activeCount} active`,
      `${activeCount} active`,
      activeCount,
    );
    return c(
      "{1} is a phrase like '2 active', for the hidden filters that have a value",
    ).ngettext(
      msgid`Show ${hiddenCount} more filter (${activeLabel})`,
      `Show ${hiddenCount} more filters (${activeLabel})`,
      hiddenCount,
    );
  }
  return ngettext(
    msgid`Show ${hiddenCount} more filter`,
    `Show ${hiddenCount} more filters`,
    hiddenCount,
  );
}

function getOverflowParameters(
  parameters: UiParameter[],
  listItemWidths: ListItemWidths | null,
): UiParameter[] {
  if (!listItemWidths) {
    return [];
  }
  const rowIndexes = getCollapsedRowItemIndexes({
    ...listItemWidths,
    isPriority: parameters.map(hasValue),
  });
  return parameters.filter((_parameter, index) => !rowIndexes.includes(index));
}

function hasValue(parameter: UiParameter) {
  return !parameterHasNoDisplayValue(parameter.value);
}
