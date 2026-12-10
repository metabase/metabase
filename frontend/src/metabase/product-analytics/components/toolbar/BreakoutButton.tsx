import { useMemo, useState } from "react";
import { t } from "ttag";

import { QueryColumnPicker } from "metabase/querying/common/components/QueryColumnPicker";
import { Button, Icon, Popover, Tooltip } from "metabase/ui";
import * as Lib from "metabase-lib";
import type { JsBreakoutClause } from "metabase-types/api";

import { getBreakout, getBreakoutName } from "../../breakout";

import S from "./BreakoutButton.module.css";

const STAGE_INDEX = -1;

/**
 * In the pressed gray of the label beside it, hovered, clicked or not: its
 * tooltip says what it does.
 */
const REMOVE_BUTTON_VARS = {
  root: {
    "--button-bg": "var(--mb-color-button-default-neutral-hover)",
    "--button-hover": "var(--mb-color-button-default-neutral-hover)",
    "--button-pressed": "var(--mb-color-button-default-neutral-hover)",
  },
};

type BreakoutButtonProps = {
  /** The query the breakout's column comes from. Undefined until it's known. */
  query: Lib.Query | undefined;
  value: JsBreakoutClause | null;
  onChange: (value: JsBreakoutClause | null) => void;
};

const toJsBreakout = (
  query: Lib.Query,
  column: Lib.ColumnMetadata,
): JsBreakoutClause | null => {
  const [clause] = Lib.breakouts(
    Lib.replaceBreakouts(query, STAGE_INDEX, column),
    STAGE_INDEX,
  );
  return clause !== undefined ? Lib.toJsBreakoutClause(clause) : null;
};

/**
 * Picks the column an analysis breaks out by. Once set, it reads "By Country",
 * with a button beside it that removes the breakout. A breakout whose column
 * is gone can still be removed. Render it in a `Button.Group`.
 */
export const BreakoutButton = ({
  query,
  value,
  onChange,
}: BreakoutButtonProps) => {
  const [isOpened, setIsOpened] = useState(false);
  const breakout = useMemo(
    () =>
      query !== undefined && value !== null ? getBreakout(query, value) : null,
    [query, value],
  );
  const isSet = value !== null;
  const label =
    breakout !== null ? t`By ${getBreakoutName(breakout)}` : t`Break out`;

  return (
    // Siblings in the parent's button group, so the remove button joins the
    // label without a button inside a button.
    <>
      <Popover opened={isOpened} position="bottom-start" onChange={setIsOpened}>
        <Popover.Target>
          <Tooltip label={t`Break out`} disabled={isOpened || isSet}>
            <Button
              variant="default"
              px={isSet ? undefined : "sm"}
              leftSection={
                isSet ? <Icon name="split_branch" aria-hidden /> : undefined
              }
              aria-label={isSet ? undefined : label}
              className={isSet ? S.setLabel : undefined}
              aria-pressed={isSet}
              disabled={query === undefined}
              onClick={() => setIsOpened(!isOpened)}
            >
              {isSet ? label : <Icon name="split_branch" />}
            </Button>
          </Tooltip>
        </Popover.Target>
        <Popover.Dropdown>
          {query !== undefined && (
            <BreakoutPicker
              query={breakout?.query ?? query}
              breakout={breakout?.clause ?? null}
              onSelect={(column) => {
                const newValue = toJsBreakout(query, column);
                if (newValue !== null) {
                  onChange(newValue);
                }
              }}
              onClose={() => setIsOpened(false)}
            />
          )}
        </Popover.Dropdown>
      </Popover>
      {isSet && (
        <Tooltip label={t`Remove breakout`}>
          <Button
            className={S.removeButton}
            variant="default"
            vars={() => REMOVE_BUTTON_VARS}
            // In a section, so it centers like other icon-only buttons.
            leftSection={<Icon name="close" aria-hidden />}
            aria-label={t`Remove breakout`}
            onClick={() => onChange(null)}
          />
        </Tooltip>
      )}
    </>
  );
};

type BreakoutPickerProps = {
  /** The query, with the current breakout as its only one, if there is one. */
  query: Lib.Query;
  breakout: Lib.BreakoutClause | null;
  onSelect: (column: Lib.ColumnMetadata) => void;
  onClose: () => void;
};

/**
 * Whether a column is the one `query` breaks out by. `breakoutPositions` lists
 * the indexes of the query's breakouts that use the column.
 */
const isBreakoutColumn = ({ breakoutPositions = [] }: Lib.ColumnDisplayInfo) =>
  breakoutPositions.length > 0;

/**
 * The event table's columns and its linked tables', with temporal bucketing
 * and binning. The current breakout's column is checked, and shows its bucket
 * or binning.
 */
const BreakoutPicker = ({
  query,
  breakout,
  onSelect,
  onClose,
}: BreakoutPickerProps) => {
  const columnGroups = useMemo(() => {
    // Breakoutable columns don't carry the breakout's bucket or binning. Swap
    // in the breakout's own column, so the picker shows them.
    const breakoutColumn =
      breakout !== null
        ? Lib.breakoutColumn(query, STAGE_INDEX, breakout)
        : null;
    const columns = Lib.breakoutableColumns(query, STAGE_INDEX).map((column) =>
      breakoutColumn !== null &&
      isBreakoutColumn(Lib.displayInfo(query, STAGE_INDEX, column))
        ? breakoutColumn
        : column,
    );
    return Lib.groupColumns(columns);
  }, [query, breakout]);

  return (
    <QueryColumnPicker
      query={query}
      stageIndex={STAGE_INDEX}
      columnGroups={columnGroups}
      hasBinning
      hasTemporalBucketing
      withInfoIcons
      checkIsColumnSelected={isBreakoutColumn}
      onSelect={onSelect}
      onClose={onClose}
    />
  );
};
