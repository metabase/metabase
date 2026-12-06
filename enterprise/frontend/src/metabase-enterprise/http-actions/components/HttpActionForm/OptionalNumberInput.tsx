import { useState } from "react";

import { NumberInput, type NumberInputProps } from "metabase/ui";

export type OptionalNumberInputProps = Omit<
  NumberInputProps,
  "value" | "onChange"
> & {
  value: number | undefined;
  onChange: (value: number | undefined) => void;
};

/**
 * Keeps what's typed as it is, such as `1.` or `2.50`, which the input reports as text, and reports the number in it.
 * Text with no number in it, such as `-`, is NaN, so that the draft can't be saved with the last number, and the field
 * says to enter one. Cleared text is undefined.
 */
export function OptionalNumberInput({
  value,
  onChange,
  ...inputProps
}: OptionalNumberInputProps) {
  const [inputValue, setInputValue] = useState<number | string>(value ?? "");
  const [reportedValue, setReportedValue] = useState(value);

  // a value that changes from outside, as when the type changes or changes are discarded, replaces what's typed
  if (!Object.is(value, reportedValue)) {
    setReportedValue(value);
    setInputValue(value ?? "");
  }

  const handleChange = (nextValue: number | string) => {
    const number = getNumber(nextValue);
    setInputValue(nextValue);
    setReportedValue(number);
    onChange(number);
  };

  return (
    <NumberInput {...inputProps} value={inputValue} onChange={handleChange} />
  );
}

function getNumber(inputValue: number | string): number | undefined {
  if (typeof inputValue === "number") {
    return inputValue;
  }
  if (inputValue === "") {
    return undefined;
  }
  const number = Number(inputValue);
  return Number.isFinite(number) ? number : NaN;
}
