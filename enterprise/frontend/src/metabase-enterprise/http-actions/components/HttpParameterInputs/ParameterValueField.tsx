import type { ChangeEvent } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { Select, TextInput, type TextInputProps, Textarea } from "metabase/ui";

import { NUMBER_INPUT_WIDTH, SHORT_INPUT_WIDTH } from "../../utils";
import {
  type FieldInputProps,
  OptionalNumberInput,
  useFieldInput,
} from "../HttpActionForm";
import { PlaceholderInput } from "../HttpRequestEditor";

import {
  type HttpActionParameterFields,
  type HttpParameterValue,
  INLINE_INPUT_WRAPPER_ORDER,
  getBooleanOptions,
  getTextOrUndefined,
} from "./utils";

const MAX_SHORT_TEXT_LENGTH = 255;

type ParameterValueFieldProps = {
  /** What chooses the input: its type and an enum's values. */
  parameter: Pick<HttpActionParameterFields, "type" | "values">;
  value: HttpParameterValue | undefined;
  /** Called with undefined when the input is cleared. */
  onChange: (value: HttpParameterValue | undefined) => void;
  label: string;
  description?: string;
  error?: string;
  /** What an empty input means. */
  placeholder?: string;
  /** The placeholders a string value completes to, such as `env.name`; without them it's plain text. */
  placeholderOptions?: readonly string[];
  required?: boolean;
  readOnly?: boolean;
  /** Whether it sits in a row with other inputs, so it takes its width instead of only being capped by it. */
  isInline?: boolean;
  /** The limits the input itself enforces on a number or a string. */
  min?: number;
  max?: number;
  maxLength?: number;
};

/**
 * An input of a value of `parameter`'s type: a default, a template's config value, an override or a test value. A date
 * is picked natively; a date and time is typed, since the native picker shows nothing for a value with a zone offset. A
 * string that can be over 255 characters long is typed in a text area.
 */
export function ParameterValueField({
  parameter,
  value,
  onChange,
  placeholderOptions,
  readOnly = false,
  isInline = false,
  min,
  max,
  maxLength,
  ...fieldProps
}: ParameterValueFieldProps) {
  const getInputProps = (width?: string): SharedInputProps => ({
    ...fieldProps,
    ...(isInline
      ? { w: width, inputWrapperOrder: INLINE_INPUT_WRAPPER_ORDER }
      : { maw: width }),
    disabled: readOnly,
  });

  const text = value === undefined ? "" : String(value);
  const handleTextChange = (
    event: ChangeEvent<HTMLInputElement | HTMLTextAreaElement>,
  ) => onChange(getTextOrUndefined(event.target.value));
  return match(parameter.type)
    .with("integer", "number", (numericType) => (
      <OptionalNumberInput
        {...getInputProps(NUMBER_INPUT_WIDTH)}
        value={typeof value === "number" ? value : undefined}
        min={min}
        max={max}
        allowDecimal={numericType === "number"}
        onChange={onChange}
      />
    ))
    .with("boolean", () => (
      <Select
        {...getInputProps(SHORT_INPUT_WIDTH)}
        data={getBooleanOptions()}
        value={typeof value === "boolean" ? String(value) : null}
        clearable
        onChange={(option) =>
          onChange(option === null ? undefined : option === "true")
        }
      />
    ))
    .with("enum", () => (
      <Select
        {...getInputProps(SHORT_INPUT_WIDTH)}
        data={[...(parameter.values ?? [])]}
        value={typeof value === "string" ? value : null}
        clearable
        onChange={(option) => onChange(option ?? undefined)}
      />
    ))
    .with("string", () => {
      if (placeholderOptions !== undefined) {
        return (
          <PlaceholderInput
            {...getInputProps(SHORT_INPUT_WIDTH)}
            value={text}
            placeholderOptions={placeholderOptions}
            onChange={(nextText) => onChange(getTextOrUndefined(nextText))}
          />
        );
      }
      if ((maxLength ?? 0) > MAX_SHORT_TEXT_LENGTH) {
        return (
          <Textarea
            {...getInputProps()}
            autosize
            minRows={3}
            maxLength={maxLength}
            value={text}
            onChange={handleTextChange}
          />
        );
      }
      return (
        <TextInput
          {...getInputProps(SHORT_INPUT_WIDTH)}
          maxLength={maxLength}
          value={text}
          onChange={handleTextChange}
        />
      );
    })
    .with("date", () => (
      <TextInput
        {...getInputProps(SHORT_INPUT_WIDTH)}
        type="date"
        value={text}
        onChange={handleTextChange}
      />
    ))
    .with("datetime", () => (
      <TextInput
        {...getInputProps(SHORT_INPUT_WIDTH)}
        description={[
          fieldProps.description,
          t`As an ISO 8601 date and time: 2026-01-31T09:00:00.`,
        ]
          .filter((part) => part !== undefined)
          .join(" ")}
        value={text}
        onChange={handleTextChange}
      />
    ))
    .exhaustive();
}

/** [[ParameterValueField]] bound to the Formik value at `name`; a cleared value removes the key. */
export function FormParameterValueField(
  props: FieldInputProps<Omit<ParameterValueFieldProps, "readOnly">>,
) {
  // every value the input reports means what it says: `false` is a value, and a cleared input is undefined
  const {
    value,
    setValue,
    inputProps: { disabled, ...fieldProps },
  } = useFieldInput<HttpParameterValue, typeof props>(props, true);
  return (
    <ParameterValueField
      {...fieldProps}
      value={value}
      readOnly={disabled}
      onChange={setValue}
    />
  );
}

type SharedInputProps = Pick<
  TextInputProps,
  | "label"
  | "description"
  | "placeholder"
  | "required"
  | "error"
  | "disabled"
  | "w"
  | "maw"
  | "inputWrapperOrder"
>;
