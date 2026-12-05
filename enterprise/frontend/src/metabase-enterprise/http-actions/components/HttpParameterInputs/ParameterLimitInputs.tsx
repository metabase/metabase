import { useField, useFormikContext } from "formik";
import { match } from "ts-pattern";
import { t } from "ttag";

import { Group } from "metabase/ui";

import { NUMBER_INPUT_WIDTH } from "../../utils";
import {
  OptionalNumberInput,
  useFormErrors,
  useFormReadOnly,
} from "../HttpActionForm";

import {
  DEFAULT_MAX_LIST_ITEMS,
  DEFAULT_MAX_STRING_LENGTH,
  type HttpParameterLimitField,
  type HttpParameterLimits,
  type HttpParameterType,
  INLINE_INPUT_WRAPPER_ORDER,
} from "./utils";

type LimitTexts = Partial<Record<HttpParameterLimitField, string>>;

export type ParameterLimitInputsProps = {
  /** The type of the parameter, or of a list's items. */
  type: HttpParameterType;
  limits: HttpParameterLimits;
  /** Called with the limit that changed, undefined when it's cleared. */
  onChange: (changes: HttpParameterLimits) => void;
  getError: (field: HttpParameterLimitField) => string | undefined;
  /** What an empty input means, by limit: by default no limit, or the server's cap on a length or a count. */
  placeholders?: LimitTexts;
  descriptions?: LimitTexts;
  readOnly?: boolean;
  /** Whether they sit in a row with other inputs, so a description goes under its input and they line up. */
  isInline?: boolean;
};

type LimitInput = {
  field: HttpParameterLimitField;
  label: string;
  placeholder: string;
  min?: number;
  allowDecimal: boolean;
};

/**
 * The limits a parameter of `type` can have: a minimum and a maximum for a number, a maximum length for a string, and a
 * minimum and a maximum number of items for a list. Nothing for a type without limits.
 */
export function ParameterLimitInputs({
  type,
  limits,
  onChange,
  getError,
  placeholders = {},
  descriptions = {},
  readOnly = false,
  isInline = false,
}: ParameterLimitInputsProps) {
  const inputs = getLimitInputs(type);
  if (inputs.length === 0) {
    return null;
  }
  return (
    <Group align="flex-start">
      {inputs.map(({ field, label, placeholder, min, allowDecimal }) => (
        <OptionalNumberInput
          key={field}
          w={NUMBER_INPUT_WIDTH}
          inputWrapperOrder={isInline ? INLINE_INPUT_WRAPPER_ORDER : undefined}
          label={label}
          description={descriptions[field]}
          error={getError(field)}
          placeholder={placeholders[field] ?? placeholder}
          value={limits[field]}
          min={min}
          allowDecimal={allowDecimal}
          disabled={readOnly}
          onChange={(limit) => onChange({ [field]: limit })}
        />
      ))}
    </Group>
  );
}

type FormParameterLimitInputsProps = Omit<
  ParameterLimitInputsProps,
  "limits" | "onChange" | "getError" | "readOnly"
> & {
  /** The Formik path of what holds the limits, such as a parameter's override or its `items`. */
  name: string;
};

/** [[ParameterLimitInputs]] bound to the limits under `name`, where their errors are too; a cleared limit is removed. */
export function FormParameterLimitInputs({
  name,
  ...inputsProps
}: FormParameterLimitInputsProps) {
  const [{ value }] = useField<HttpParameterLimits | undefined>(name);
  const { setFieldValue } = useFormikContext();
  const errors = useFormErrors();
  const readOnly = useFormReadOnly();
  return (
    <ParameterLimitInputs
      {...inputsProps}
      limits={value ?? {}}
      getError={(field) => errors[`${name}.${field}`]}
      readOnly={readOnly}
      onChange={(changes) =>
        Object.entries(changes).forEach(([field, limit]) =>
          setFieldValue(`${name}.${field}`, limit),
        )
      }
    />
  );
}

function getLimitInputs(type: HttpParameterType): LimitInput[] {
  return match(type)
    .with("integer", "number", (numericType): LimitInput[] => [
      {
        field: "min",
        label: t`Minimum`,
        placeholder: t`No minimum`,
        allowDecimal: numericType === "number",
      },
      {
        field: "max",
        label: t`Maximum`,
        placeholder: t`No maximum`,
        allowDecimal: numericType === "number",
      },
    ])
    .with("string", (): LimitInput[] => [
      {
        field: "max_length",
        label: t`Maximum length`,
        placeholder: String(DEFAULT_MAX_STRING_LENGTH),
        min: 1,
        allowDecimal: false,
      },
    ])
    .with("list", (): LimitInput[] => [
      {
        field: "min_items",
        label: t`Minimum items`,
        placeholder: t`No minimum`,
        min: 0,
        allowDecimal: false,
      },
      {
        field: "max_items",
        label: t`Maximum items`,
        placeholder: String(DEFAULT_MAX_LIST_ITEMS),
        min: 0,
        allowDecimal: false,
      },
    ])
    .otherwise(() => []);
}
