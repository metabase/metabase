export type CheckboxValueOption = {
  value: string;
  label: string;
};

export type CheckboxValueItem = CheckboxValueOption & {
  isChecked: boolean;
};

type CheckboxValueListState = {
  items: CheckboxValueItem[];
  hasItems: boolean;
  isSearching: boolean;
  isSelectedAll: boolean;
  isSelectedAllIndeterminate: boolean;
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
  const orderedOptions = new Map<string, CheckboxValueOption>();
  const add = (value: string) => {
    if (!orderedOptions.has(value)) {
      orderedOptions.set(
        value,
        optionsByValue.get(value) ?? { value, label: value },
      );
    }
  };
  // list order: previously-selected first, custom values last
  initialValues.forEach(add);
  options.forEach(({ value }) => add(value));
  selectedValues.forEach(add);

  const search = query.trim().toLowerCase();
  const selected = new Set(selectedValues);
  const items = Array.from(orderedOptions.values())
    .filter(({ label }) => label.toLowerCase().includes(search))
    .map((option) => ({ ...option, isChecked: selected.has(option.value) }));

  const isSelectedAll = selected.size === items.length;
  const isSelectedAllIndeterminate =
    selected.size > 0 && selected.size < items.length;

  return {
    items,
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
