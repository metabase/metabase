import type { CheckboxValueOption } from "./types";

export type CheckboxValueItem = CheckboxValueOption & {
  isChecked: boolean;
};

export const MAX_UNCHECKED_VALUES = 100;

type CheckboxValueListState = {
  items: CheckboxValueItem[];
  visibleItems: CheckboxValueItem[];
  hasItems: boolean;
  isSearching: boolean;
  isSelectedAll: boolean;
  isSelectedAllIndeterminate: boolean;
};

const getVisibleItems = (items: CheckboxValueItem[]): CheckboxValueItem[] => {
  const firstUncheckedItems = new Set(
    items.filter(({ isChecked }) => !isChecked).slice(0, MAX_UNCHECKED_VALUES),
  );
  return items.filter(
    (item) => item.isChecked || firstUncheckedItems.has(item),
  );
};

export const getListState = (
  options: readonly CheckboxValueOption[],
  selectedValues: readonly string[],
  initialValues: readonly string[],
  query: string,
): CheckboxValueListState => {
  const optionsByValue = new Map(
    options.map((option) => [option.value, option]),
  );
  // list order: previously-selected first, new custom values last
  const values = new Set([
    ...initialValues,
    ...optionsByValue.keys(),
    ...selectedValues,
  ]);
  const search = query.trim().toLowerCase();
  const selected = new Set(selectedValues);
  const items = Array.from(
    values,
    (value) => optionsByValue.get(value) ?? { value, label: value },
  )
    .filter(({ label }) => label.toLowerCase().includes(search))
    .map((option) => ({ ...option, isChecked: selected.has(option.value) }));

  const isSelectedAll = selected.size === items.length;
  const isSelectedAllIndeterminate =
    selected.size > 0 && selected.size < items.length;

  return {
    items,
    visibleItems: getVisibleItems(items),
    hasItems: items.length > 0,
    isSearching: search !== "",
    isSelectedAll,
    isSelectedAllIndeterminate,
  };
};

export const toggleValue = (
  selectedValues: readonly string[],
  value: string,
): string[] =>
  selectedValues.includes(value)
    ? selectedValues.filter((selected) => selected !== value)
    : [...selectedValues, value];
