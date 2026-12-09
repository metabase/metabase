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
  Flex,
  ScrollArea,
  Text,
  useCombobox,
} from "metabase/ui";

import type { CheckboxValueOption } from "./types";
import { getListState, toggleValue } from "./utils";

type CheckboxValueListProps = {
  options: readonly CheckboxValueOption[];
  selectedValues: readonly string[];
  query: string;
  /** key handler routed from the input */
  keys: Ref<KeyHandler>;
  allowSelectAll: boolean;
  /** shown above the options, but not with `emptyMessage` */
  topContent?: ReactNode;
  emptyMessage: ReactNode;
  onChange: (values: string[]) => void;
};

type RowProps = {
  label: string;
  isChecked: boolean;
  isIndeterminate?: boolean;
  isStacked?: boolean;
  onClick: () => void;
};

const Row = ({
  label,
  isChecked,
  isIndeterminate,
  isStacked,
  onClick,
}: RowProps) => (
  <Combobox.Option
    value={label}
    aria-checked={isIndeterminate ? "mixed" : isChecked}
    onClick={onClick}
  >
    <Flex align="center" gap="sm" miw={0}>
      <Checkbox
        variant={isStacked ? "stacked" : undefined}
        checked={isChecked}
        indeterminate={isIndeterminate}
        readOnly
        aria-hidden
        tabIndex={-1}
      />
      <Text c="inherit" truncate>
        {label}
      </Text>
    </Flex>
  </Combobox.Option>
);

/** A multi-select checkbox list without its own input */
export const CheckboxValueList = ({
  options,
  selectedValues,
  query,
  keys,
  allowSelectAll,
  topContent,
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

  useEffect(() => {
    if (isSearching && hasItems) {
      selectOption(0);
    } else {
      resetSelectedOption();
    }
  }, [isSearching, hasItems, query, selectOption, resetSelectedOption]);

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

  return (
    <Combobox store={store}>
      <Box w="20rem">
        {topContent}
        <ScrollArea.Autosize
          mah="25rem"
          type="auto"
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
                onClick={() =>
                  onChange(isSelectedAll ? [] : items.map(({ value }) => value))
                }
              />
            )}
            {items.map(({ value, label, isChecked }) => (
              <Row
                key={value}
                label={label}
                isChecked={isChecked}
                onClick={() => onChange(toggleValue(selectedValues, value))}
              />
            ))}
          </Combobox.Options>
        </ScrollArea.Autosize>
      </Box>
    </Combobox>
  );
};
