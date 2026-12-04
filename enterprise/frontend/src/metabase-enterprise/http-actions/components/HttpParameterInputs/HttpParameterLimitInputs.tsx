import { match } from "ts-pattern";
import { t } from "ttag";

import { Group } from "metabase/ui";

import { NUMBER_INPUT_WIDTH } from "../../utils";
import { OptionalNumberInput } from "../OptionalNumberInput";

import type {
  HttpParameterLimitField,
  HttpParameterLimits,
  HttpParameterType,
} from "./utils";

type HttpParameterLimitInputsProps = {
  type: HttpParameterType;
  limits: HttpParameterLimits;
  /** What an empty input means, by limit; none by default. */
  placeholders?: HttpParameterLimitPlaceholders;
  /** What an empty maximum length means; the backend's cap by default. */
  maxLengthDescription?: string;
  getFieldError: (field: HttpParameterLimitField) => string | undefined;
  disabled: boolean;
  /** Whether they sit in a row with other inputs, so they take their width instead of only being capped by it. */
  isInline?: boolean;
  /** Called with the limit that changed, undefined when it's cleared. */
  onChange: (changes: HttpParameterLimits) => void;
};

type HttpParameterLimitPlaceholders = Partial<
  Record<HttpParameterLimitField, string>
>;

/** The limits a parameter of `type` can have: a minimum and a maximum for a number, a maximum length for a string. */
export function HttpParameterLimitInputs({
  type,
  limits,
  placeholders = {},
  maxLengthDescription = t`Without one, at most 65,536 characters.`,
  getFieldError,
  disabled,
  isInline = false,
  onChange,
}: HttpParameterLimitInputsProps) {
  return match(type)
    .with("integer", "number", (numericType) => (
      <Group align="flex-start">
        <OptionalNumberInput
          w={NUMBER_INPUT_WIDTH}
          label={t`Minimum`}
          error={getFieldError("min")}
          placeholder={placeholders.min ?? t`No minimum`}
          value={limits.min}
          allowDecimal={numericType === "number"}
          disabled={disabled}
          onChange={(min) => onChange({ min })}
        />
        <OptionalNumberInput
          w={NUMBER_INPUT_WIDTH}
          label={t`Maximum`}
          error={getFieldError("max")}
          placeholder={placeholders.max ?? t`No maximum`}
          value={limits.max}
          allowDecimal={numericType === "number"}
          disabled={disabled}
          onChange={(max) => onChange({ max })}
        />
      </Group>
    ))
    .with("string", () => (
      <OptionalNumberInput
        {...(isInline
          ? { w: NUMBER_INPUT_WIDTH }
          : { maw: NUMBER_INPUT_WIDTH })}
        label={t`Maximum length`}
        error={getFieldError("max_length")}
        description={maxLengthDescription}
        placeholder={placeholders.max_length ?? t`No maximum`}
        value={limits.max_length}
        min={1}
        allowDecimal={false}
        disabled={disabled}
        onChange={(max_length) => onChange({ max_length })}
      />
    ))
    .otherwise(() => null);
}
