import {
  type ChangeEvent,
  type SyntheticEvent,
  useEffect,
  useState,
} from "react";
import { useLatest } from "react-use";

import {
  Combobox,
  TextInput,
  type TextInputProps,
  useCombobox,
} from "metabase/ui";

import { getPlaceholderSuggestions } from "../../utils";
import { useHttpActionField } from "../HttpActionForm";

const PLACEHOLDER_END = /^\s*\}\}/;

type PlaceholderInputProps = Omit<TextInputProps, "value" | "onChange"> & {
  value: string;
  /** The placeholders it offers, without braces: `params.deal_id`. */
  placeholderOptions: readonly string[];
  onChange: (value: string) => void;
};

export function PlaceholderInput({
  value,
  placeholderOptions,
  onChange,
  ...inputProps
}: PlaceholderInputProps) {
  const combobox = useCombobox();
  // the store is a new object on each render
  const comboboxRef = useLatest(combobox);
  const [cursor, setCursor] = useState(value.length);
  const suggestions = getPlaceholderSuggestions(
    value.slice(0, cursor),
    placeholderOptions,
  );
  const options = suggestions?.options ?? [];
  const optionsKey = options.join("\n");

  useEffect(() => {
    // so that Enter takes the first suggestion without moving to it first
    comboboxRef.current.selectFirstOption();
  }, [comboboxRef, optionsKey]);

  const handleChange = (event: ChangeEvent<HTMLInputElement>) => {
    const { value: nextValue, selectionStart } = event.currentTarget;
    setCursor(selectionStart ?? nextValue.length);
    onChange(nextValue);
    combobox.openDropdown();
  };

  const handleSelect = (event: SyntheticEvent<HTMLInputElement>) => {
    setCursor(event.currentTarget.selectionStart ?? value.length);
  };

  const handleOptionSubmit = (option: string) => {
    if (suggestions === null) {
      return;
    }
    const placeholder = `{{${option}}}`;
    const rest = value.slice(cursor).replace(PLACEHOLDER_END, "");
    onChange(value.slice(0, suggestions.from) + placeholder + rest);
    setCursor(suggestions.from + placeholder.length);
    combobox.closeDropdown();
  };

  return (
    <Combobox store={combobox} onOptionSubmit={handleOptionSubmit}>
      <Combobox.Target>
        <TextInput
          {...inputProps}
          value={value}
          onChange={handleChange}
          onSelect={handleSelect}
          onBlur={() => combobox.closeDropdown()}
        />
      </Combobox.Target>
      <Combobox.Dropdown hidden={options.length === 0}>
        <Combobox.Options>
          {options.map((option) => (
            <Combobox.Option key={option} value={option}>
              {option}
            </Combobox.Option>
          ))}
        </Combobox.Options>
      </Combobox.Dropdown>
    </Combobox>
  );
}

type PlaceholderFieldProps = Omit<
  PlaceholderInputProps,
  "value" | "onChange" | "error"
> & {
  name: string;
};

/** [[PlaceholderInput]] bound to the text at `name`, which is always there, so a cleared one holds `""`. */
export function PlaceholderField({
  name,
  ...inputProps
}: PlaceholderFieldProps) {
  const { value, setValue, error, readOnly } = useHttpActionField<string>(
    name,
    { keepBlank: true },
  );
  return (
    <PlaceholderInput
      {...inputProps}
      value={value ?? ""}
      error={error}
      disabled={readOnly}
      onChange={setValue}
    />
  );
}
