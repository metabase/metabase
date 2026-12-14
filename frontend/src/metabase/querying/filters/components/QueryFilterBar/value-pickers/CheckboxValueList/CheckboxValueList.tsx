import {
  type ReactNode,
  type Ref,
  useEffect,
  useImperativeHandle,
  useState,
} from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import type { KeyHandler } from "metabase/filter-bar";
import {
  Box,
  Checkbox,
  Combobox,
  Ellipsified,
  Flex,
  ScrollArea,
  Text,
  useCombobox,
} from "metabase/ui";
import { formatNumber } from "metabase/utils/formatting";

import { StatsLayout } from "../../stats/StatsLayout";

import S from "./CheckboxValueList.module.css";
import type { CheckboxValueOption } from "./types";
import { getListState, toggleValue } from "./utils";

type CheckboxValueListProps = {
  options: readonly CheckboxValueOption[];
  selectedValues: readonly string[];
  query: string;
  /** key handler routed from the input */
  keys: Ref<KeyHandler>;
  allowSelectAll: boolean;
  counts: ReadonlyMap<string, number> | null;
  emptyMessage: ReactNode;
  onChange: (values: string[]) => void;
};

const MAX_BAR_VALUES = 8;

type CountsType = "bars" | "inline";

type RowCount = { label: string; share: number };

type RowProps = {
  label: string;
  isChecked: boolean;
  isIndeterminate?: boolean;
  isStacked?: boolean;
  countsType: CountsType;
  count?: RowCount;
  index: number;
  onClick: () => void;
};

const Row = ({
  label,
  isChecked,
  isIndeterminate,
  isStacked,
  countsType,
  count,
  index,
  onClick,
}: RowProps) => {
  const option = (
    <Combobox.Option
      className={S.option}
      value={label}
      aria-checked={isIndeterminate ? "mixed" : isChecked}
      onClick={onClick}
    >
      <Flex align="center" gap="sm" miw={0} w="100%">
        <Checkbox
          variant={isStacked ? "stacked" : undefined}
          checked={isChecked}
          indeterminate={isIndeterminate}
          readOnly
          aria-hidden
          tabIndex={-1}
        />
        <Ellipsified>{label}</Ellipsified>
        {countsType === "inline" && count && (
          <Text
            className={S.count}
            style={{ "--row-index": index }}
            fz="sm"
            c="text-secondary"
          >
            {count.label}
          </Text>
        )}
      </Flex>
    </Combobox.Option>
  );

  if (countsType !== "bars") {
    return option;
  }

  return (
    <Box className={S.row} style={{ "--row-index": index }}>
      {option}
      <Box className={S.barCell} aria-hidden onClick={onClick}>
        {count && (
          <>
            <Box className={S.bar} style={{ "--bar-share": count.share }} />
            <Text className={S.barLabel} fz="sm" fw="bold">
              {count.label}
            </Text>
          </>
        )}
      </Box>
    </Box>
  );
};

const getRowCount = (
  counts: ReadonlyMap<string, number>,
  value: string,
  maxCount: number,
): RowCount => {
  const count = counts.get(value) ?? 0;
  return {
    label: formatNumber(count, { compact: true }),
    share: maxCount > 0 ? count / maxCount : 0,
  };
};

/** A multi-select checkbox list without its own input */
export const CheckboxValueList = ({
  options,
  selectedValues,
  query,
  keys,
  allowSelectAll,
  counts,
  emptyMessage,
  onChange,
}: CheckboxValueListProps) => {
  const store = useCombobox();
  const [initialValues] = useState(selectedValues);
  const {
    items,
    hasItems,
    isSearching,
    isSelectedAll,
    isSelectedAllIndeterminate,
  } = getListState(options, selectedValues, initialValues, query);

  const { selectOption, resetSelectedOption } = store;

  // reset highlight when items list changes
  const itemsKey = JSON.stringify(items.map(({ value }) => value));
  useEffect(() => {
    if (isSearching && hasItems) {
      selectOption(0);
    } else {
      resetSelectedOption();
    }
  }, [isSearching, hasItems, itemsKey, selectOption, resetSelectedOption]);

  useImperativeHandle(keys, () => (event: KeyboardEvent) => {
    return match(event.key)
      .with("ArrowDown", () => {
        store.selectNextOption();
        return true;
      })
      .with("ArrowUp", () => {
        store.selectPreviousOption();
        return true;
      })
      .with("Enter", () => {
        const hasSelected = store.getSelectedOptionIndex() >= 0;
        store.clickSelectedOption();
        return hasSelected;
      })
      .otherwise(() => false);
  });

  if (!hasItems) {
    return emptyMessage;
  }

  const maxCount = counts
    ? Math.max(0, ...items.map(({ value }) => counts.get(value) ?? 0))
    : 0;

  const wantsBars = counts ? options.length <= MAX_BAR_VALUES : false;

  return (
    <StatsLayout wantsPanel={wantsBars}>
      {(isPanelOpen) => {
        const countsType = wantsBars && isPanelOpen ? "bars" : "inline";
        return (
          <Combobox store={store}>
            <ScrollArea.Autosize
              mah="25rem"
              type="auto"
              scrollbars="y"
              styles={{ content: { minWidth: 0 } }} // only autosize vertically
            >
              <Combobox.Options
                px="lg"
                py="md"
                // clear keyboard-managed highlight when selecting by clicking
                onMouseDown={resetSelectedOption}
              >
                {allowSelectAll && !isSearching && (
                  <Row
                    label={t`Select all`}
                    isChecked={isSelectedAll}
                    isIndeterminate={isSelectedAllIndeterminate}
                    isStacked
                    countsType={countsType}
                    index={0}
                    onClick={() =>
                      onChange(
                        isSelectedAll ? [] : items.map(({ value }) => value),
                      )
                    }
                  />
                )}
                {items.map(({ value, label, isChecked }, index) => (
                  <Row
                    key={value}
                    label={label}
                    isChecked={isChecked}
                    countsType={countsType}
                    count={
                      counts ? getRowCount(counts, value, maxCount) : undefined
                    }
                    index={index}
                    onClick={() => onChange(toggleValue(selectedValues, value))}
                  />
                ))}
              </Combobox.Options>
            </ScrollArea.Autosize>
          </Combobox>
        );
      }}
    </StatsLayout>
  );
};
