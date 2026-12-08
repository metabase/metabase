import { type Ref, useEffect, useImperativeHandle, useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import {
  Box,
  Checkbox,
  Combobox,
  Flex,
  ScrollArea,
  Text,
  useCombobox,
} from "metabase/ui";

import { type CheckboxValueOption, getListState, toggleValue } from "./utils";

type CheckboxValueListProps = {
  options: readonly CheckboxValueOption[];
  selectedValues: readonly string[];
  query: string;
  /** key handler routed from the input */
  keys: Ref<(event: KeyboardEvent) => boolean>;
  allowSelectAll: boolean;
  onChange: (values: string[]) => void;
};

const LIST_WIDTH = "20rem";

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
    <Flex align="center" gap="sm">
      <Checkbox
        variant={isStacked ? "stacked" : undefined}
        checked={isChecked}
        indeterminate={isIndeterminate}
        readOnly
        aria-hidden
        tabIndex={-1}
      />
      <Text c="inherit">{label}</Text>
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

  const toggle = (values: string[]) => {
    resetSelectedOption();
    onChange(values);
  };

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
    return (
      <Text w={LIST_WIDTH} c="text-secondary" px="lg" py="lg">
        {t`Press Enter to use “${query.trim()}”`}
      </Text>
    );
  }

  return (
    <Combobox store={store}>
      <Box
        w={LIST_WIDTH}
        onMouseDownCapture={(event) => event.preventDefault()}
      >
        <ScrollArea.Autosize mah="25rem" type="auto">
          <Combobox.Options px="lg" py="md">
            {allowSelectAll && !isSearching && (
              <Row
                label={t`Select all`}
                isChecked={isSelectedAll}
                isIndeterminate={isSelectedAllIndeterminate}
                isStacked
                onClick={() =>
                  toggle(isSelectedAll ? [] : items.map(({ value }) => value))
                }
              />
            )}
            {items.map(({ value, label, isChecked }) => (
              <Row
                key={value}
                label={label}
                isChecked={isChecked}
                onClick={() => toggle(toggleValue(selectedValues, value))}
              />
            ))}
          </Combobox.Options>
        </ScrollArea.Autosize>
      </Box>
    </Combobox>
  );
};
