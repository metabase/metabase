import { match } from "ts-pattern";
import { t } from "ttag";

import { Group } from "metabase/ui";

import { NUMBER_INPUT_WIDTH } from "../../utils";
import { OptionalNumberInput } from "../OptionalNumberInput";

import {
  DEFAULT_MAX_LIST_ITEMS,
  DEFAULT_MAX_STRING_LENGTH,
  type HttpParameterLimitField,
  type HttpParameterLimits,
  type HttpParameterType,
  INLINE_INPUT_WRAPPER_ORDER,
} from "./utils";

type HttpParameterLimitInputsProps = {
  type: HttpParameterType;
  limits: HttpParameterLimits;
  /** What an empty input means, by limit: none by default, and for a maximum length or count the server's cap. */
  placeholders?: HttpParameterLimitTexts;
  descriptions?: HttpParameterLimitTexts;
  getFieldError: (field: HttpParameterLimitField) => string | undefined;
  disabled: boolean;
  /** Whether they sit in a row with other inputs, so they take their width instead of only being capped by it. */
  isInline?: boolean;
  /** Called with the limit that changed, undefined when it's cleared. */
  onChange: (changes: HttpParameterLimits) => void;
};

type HttpParameterLimitTexts = Partial<Record<HttpParameterLimitField, string>>;

/**
 * The limits a parameter of `type` can have: a minimum and a maximum for a number, a maximum length for a string, and a
 * minimum and a maximum number of items for a list.
 */
export function HttpParameterLimitInputs({
  type,
  limits,
  placeholders = {},
  descriptions = {},
  getFieldError,
  disabled,
  isInline = false,
  onChange,
}: HttpParameterLimitInputsProps) {
  const inputWrapperOrder = isInline ? INLINE_INPUT_WRAPPER_ORDER : undefined;

  return match(type)
    .with("integer", "number", (numericType) => (
      <Group align="flex-start">
        <OptionalNumberInput
          w={NUMBER_INPUT_WIDTH}
          inputWrapperOrder={inputWrapperOrder}
          label={t`Minimum`}
          description={descriptions.min}
          error={getFieldError("min")}
          placeholder={placeholders.min ?? t`No minimum`}
          value={limits.min}
          allowDecimal={numericType === "number"}
          disabled={disabled}
          onChange={(min) => onChange({ min })}
        />
        <OptionalNumberInput
          w={NUMBER_INPUT_WIDTH}
          inputWrapperOrder={inputWrapperOrder}
          label={t`Maximum`}
          description={descriptions.max}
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
        inputWrapperOrder={inputWrapperOrder}
        label={t`Maximum length`}
        error={getFieldError("max_length")}
        description={descriptions.max_length}
        placeholder={
          placeholders.max_length ?? String(DEFAULT_MAX_STRING_LENGTH)
        }
        value={limits.max_length}
        min={1}
        allowDecimal={false}
        disabled={disabled}
        onChange={(max_length) => onChange({ max_length })}
      />
    ))
    .with("list", () => (
      <Group align="flex-start">
        <OptionalNumberInput
          w={NUMBER_INPUT_WIDTH}
          inputWrapperOrder={inputWrapperOrder}
          label={t`Minimum items`}
          description={descriptions.min_items}
          error={getFieldError("min_items")}
          placeholder={placeholders.min_items ?? t`No minimum`}
          value={limits.min_items}
          min={0}
          allowDecimal={false}
          disabled={disabled}
          onChange={(min_items) => onChange({ min_items })}
        />
        <OptionalNumberInput
          w={NUMBER_INPUT_WIDTH}
          inputWrapperOrder={inputWrapperOrder}
          label={t`Maximum items`}
          description={descriptions.max_items}
          error={getFieldError("max_items")}
          placeholder={placeholders.max_items ?? String(DEFAULT_MAX_LIST_ITEMS)}
          value={limits.max_items}
          min={0}
          allowDecimal={false}
          disabled={disabled}
          onChange={(max_items) => onChange({ max_items })}
        />
      </Group>
    ))
    .otherwise(() => null);
}
