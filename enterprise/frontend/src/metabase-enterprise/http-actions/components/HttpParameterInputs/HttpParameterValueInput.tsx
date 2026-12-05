import { match } from "ts-pattern";

import { Select, TextInput } from "metabase/ui";

import { NUMBER_INPUT_WIDTH, SHORT_INPUT_WIDTH } from "../../utils";
import { PlaceholderInput } from "../HttpRequestEditor";
import { OptionalNumberInput } from "../OptionalNumberInput";

import {
  type HttpParameterScalarType,
  type HttpParameterValue,
  INLINE_INPUT_WRAPPER_ORDER,
  getBooleanOptions,
  getDateFormatHint,
  getTextOrUndefined,
  parseBooleanOption,
} from "./utils";

type HttpParameterValueInputProps = {
  /** A list's value has [[HttpParameterListInput]] instead. */
  type: HttpParameterScalarType;
  /** The values an enum can have. */
  values?: string[];
  value: HttpParameterValue | undefined;
  label: string;
  description?: string;
  /** What an empty input means. */
  placeholder?: string;
  required?: boolean;
  error: string | undefined;
  disabled: boolean;
  /** The placeholders a string value completes to, such as `env.name`; without them it's plain text. */
  placeholderOptions?: readonly string[];
  /** Whether it sits in a row with other inputs, so it takes its width instead of only being capped by it. */
  isInline?: boolean;
  /** The limits the input itself enforces on a number or a string. */
  min?: number;
  max?: number;
  maxLength?: number;
  /** Called with undefined when the input is cleared. */
  onChange: (value: HttpParameterValue | undefined) => void;
};

/** An input of a value of a parameter's type, such as its default, or a template's config value. */
export function HttpParameterValueInput({
  type,
  values = [],
  value,
  description,
  placeholderOptions,
  isInline = false,
  min,
  max,
  maxLength,
  onChange,
  ...fieldProps
}: HttpParameterValueInputProps) {
  const text = getText(value);
  const getLayoutProps = (width: string) =>
    isInline
      ? { w: width, inputWrapperOrder: INLINE_INPUT_WRAPPER_ORDER }
      : { maw: width };

  return match(type)
    .with("integer", "number", (numericType) => (
      <OptionalNumberInput
        {...fieldProps}
        {...getLayoutProps(NUMBER_INPUT_WIDTH)}
        description={description}
        value={typeof value === "number" ? value : undefined}
        min={min}
        max={max}
        allowDecimal={numericType === "number"}
        onChange={onChange}
      />
    ))
    .with("boolean", () => (
      <Select
        {...fieldProps}
        {...getLayoutProps(SHORT_INPUT_WIDTH)}
        description={description}
        data={getBooleanOptions()}
        value={typeof value === "boolean" ? String(value) : null}
        clearable
        onChange={(option: string | null) =>
          onChange(parseBooleanOption(option))
        }
      />
    ))
    .with("enum", () => (
      <Select
        {...fieldProps}
        {...getLayoutProps(SHORT_INPUT_WIDTH)}
        description={description}
        data={values}
        value={typeof value === "string" ? value : null}
        clearable
        onChange={(option: string | null) => onChange(option ?? undefined)}
      />
    ))
    .with("string", () =>
      placeholderOptions !== undefined ? (
        <PlaceholderInput
          {...fieldProps}
          {...getLayoutProps(SHORT_INPUT_WIDTH)}
          description={description}
          value={text}
          placeholderOptions={placeholderOptions}
          onChange={(nextText) => onChange(getTextOrUndefined(nextText))}
        />
      ) : (
        <TextInput
          {...fieldProps}
          {...getLayoutProps(SHORT_INPUT_WIDTH)}
          description={description}
          maxLength={maxLength}
          value={text}
          onChange={(event) => onChange(getTextOrUndefined(event.target.value))}
        />
      ),
    )
    .with("date", "datetime", (dateType) => (
      <TextInput
        {...fieldProps}
        {...getLayoutProps(SHORT_INPUT_WIDTH)}
        description={[description, getDateFormatHint(dateType)]
          .filter((part) => part !== undefined)
          .join(" ")}
        value={text}
        onChange={(event) => onChange(getTextOrUndefined(event.target.value))}
      />
    ))
    .exhaustive();
}

function getText(value: HttpParameterValue | undefined): string {
  return value === undefined ? "" : String(value);
}
