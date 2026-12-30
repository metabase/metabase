import {
  type AutocompleteProps as MantineAutocompleteProps,
  getOptionsLockup,
  getParsedComboboxData,
  isOptionsGroup,
  useCombobox,
} from "@mantine/core";
import {
  type ChangeEvent,
  type FocusEvent,
  type MouseEvent,
  useCallback,
  useEffect,
  useLayoutEffect,
  useMemo,
  useState,
} from "react";
import { usePrevious } from "react-use";

type UseAutocompleteProps = {
  value?: string;
  defaultValue?: string;
  data?: MantineAutocompleteProps["data"];
  selectFirstOptionOnChange?: boolean;
  autoSelectOnBlur?: boolean;
  openOnFocus?: boolean;
  parseValue: (rawValue: string) => string | null;
  onChange?: (value: string) => void;
  onSearchChange?: (rawValue: string) => void;
  onFocus?: (event: FocusEvent<HTMLInputElement>) => void;
  onBlur?: (event: FocusEvent<HTMLInputElement>) => void;
  onClick?: (event: MouseEvent<HTMLInputElement>) => void;
  onDropdownOpen?: () => void;
  onDropdownClose?: () => void;
  onOptionSubmit?: (value: string) => void;
};

export const useAutocomplete = ({
  value,
  defaultValue,
  data,
  selectFirstOptionOnChange,
  autoSelectOnBlur,
  openOnFocus = true,
  parseValue,
  onChange,
  onSearchChange,
  onFocus,
  onBlur,
  onClick,
  onDropdownOpen,
  onDropdownClose,
  onOptionSubmit,
}: UseAutocompleteProps) => {
  const parsedData = useMemo(() => getParsedComboboxData(data), [data]);
  const parsedOptions = useMemo(
    () =>
      parsedData.flatMap((item) => (isOptionsGroup(item) ? item.items : item)),
    [parsedData],
  );
  const optionsKey = useMemo(
    () => parsedOptions.map((option) => option.value).join(" "),
    [parsedOptions],
  );
  const { valueLockup, labelLockup } = useMemo(
    () => ({
      valueLockup: getOptionsLockup(parsedData),
      labelLockup: Object.fromEntries(
        parsedOptions.map((option) => [option.label, option] as const),
      ),
    }),
    [parsedData, parsedOptions],
  );

  const formatValue = useCallback(
    (rawValue: string) => valueLockup[rawValue]?.label ?? rawValue,
    [valueLockup],
  );

  const resolveValue = useCallback(
    (rawValue: string) => {
      const match = valueLockup[rawValue] ?? labelLockup[rawValue];
      return match?.value ?? parseValue(rawValue) ?? "";
    },
    [valueLockup, labelLockup, parseValue],
  );

  const [inputValue, setInputValue] = useState(() =>
    formatValue(value ?? defaultValue ?? ""),
  );
  const previousValue = usePrevious(value);

  const combobox = useCombobox({
    onDropdownOpen,
    onDropdownClose: () => {
      onDropdownClose?.();
      combobox.resetSelectedOption();
    },
  });

  useEffect(() => {
    if (value === previousValue) {
      return;
    }
    if (resolveValue(inputValue) !== value) {
      setInputValue(formatValue(value ?? ""));
    }
  }, [value, previousValue, inputValue, resolveValue, formatValue]);

  const { dropdownOpened, selectFirstOption: selectFirst } = combobox;

  const selectFirstOption = useCallback(() => {
    if (selectFirstOptionOnChange && dropdownOpened) {
      selectFirst();
    }
  }, [selectFirstOptionOnChange, dropdownOpened, selectFirst]);

  // list change (typing / backend load): select before paint to avoid flicker
  useLayoutEffect(selectFirstOption, [
    optionsKey,
    inputValue,
    selectFirstOption,
  ]);
  // dropdown open: after paint, since Combobox.Options registers listId in a passive effect
  useEffect(selectFirstOption, [dropdownOpened, selectFirstOption]);

  const handleSearchChange = (rawValue: string) => {
    setInputValue(rawValue);
    onSearchChange?.(rawValue);
    onChange?.(resolveValue(rawValue));
  };

  const handleInputChange = (event: ChangeEvent<HTMLInputElement>) => {
    handleSearchChange(event.currentTarget.value);
    combobox.openDropdown();
  };

  const handleFocus = (event: FocusEvent<HTMLInputElement>) => {
    if (openOnFocus) {
      combobox.openDropdown();
    }
    onFocus?.(event);
  };

  const handleBlur = (event: FocusEvent<HTMLInputElement>) => {
    if (autoSelectOnBlur) {
      combobox.clickSelectedOption();
    }
    combobox.closeDropdown();
    onBlur?.(event);
  };

  const handleClick = (event: MouseEvent<HTMLInputElement>) => {
    combobox.openDropdown();
    onClick?.(event);
  };

  const handleOptionSubmit = (optionValue: string) => {
    onOptionSubmit?.(optionValue);
    handleSearchChange(formatValue(optionValue));
    combobox.closeDropdown();
  };

  return {
    combobox,
    parsedData,
    inputValue,
    handleInputChange,
    handleFocus,
    handleBlur,
    handleClick,
    handleOptionSubmit,
  };
};
