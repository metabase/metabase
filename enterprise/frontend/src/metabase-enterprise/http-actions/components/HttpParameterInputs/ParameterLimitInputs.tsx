import { useField, useFormikContext } from "formik";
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
  LIMIT_FIELDS,
} from "./utils";

type LimitTexts = Partial<Record<HttpParameterLimitField, string>>;

type ParameterLimitInputsProps = {
  /** The type of the parameter, or of a list's items. */
  type: HttpParameterType;
  limits: HttpParameterLimits;
  /** Called with the limit that changed, undefined when it's cleared. */
  onChange: (changes: HttpParameterLimits) => void;
  /** Where each limit's error is among the form's, under its field: `${errorKey}.min`. */
  errorKey: string;
  /** What an empty input means, by limit: by default no limit, or the server's cap on a length or a count. */
  placeholders?: LimitTexts;
  descriptions?: LimitTexts;
  /** Whether they sit in a row with other inputs, so a description goes under its input and they line up. */
  isInline?: boolean;
};

/**
 * The limits a parameter of `type` can have: a minimum and a maximum for a number, a maximum length for a string, and a
 * minimum and a maximum number of items for a list. Nothing for a type without limits. They're disabled while the form
 * is read-only.
 */
export function ParameterLimitInputs({
  type,
  limits,
  onChange,
  errorKey,
  placeholders = {},
  descriptions = {},
  isInline = false,
}: ParameterLimitInputsProps) {
  const errors = useFormErrors();
  const readOnly = useFormReadOnly();
  const fields = LIMIT_FIELDS[type];
  if (fields.length === 0) {
    return null;
  }
  const texts = getLimitTexts();
  return (
    <Group align="flex-start">
      {fields.map((field) => (
        <OptionalNumberInput
          key={field}
          w={NUMBER_INPUT_WIDTH}
          inputWrapperOrder={isInline ? INLINE_INPUT_WRAPPER_ORDER : undefined}
          label={texts[field].label}
          description={descriptions[field]}
          error={errors[`${errorKey}.${field}`]}
          placeholder={placeholders[field] ?? texts[field].placeholder}
          value={limits[field]}
          min={texts[field].min}
          allowDecimal={type === "number"}
          disabled={readOnly}
          onChange={(limit) => onChange({ [field]: limit })}
        />
      ))}
    </Group>
  );
}

type FormParameterLimitInputsProps = Omit<
  ParameterLimitInputsProps,
  "limits" | "onChange" | "errorKey"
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
  return (
    <ParameterLimitInputs
      {...inputsProps}
      limits={value ?? {}}
      errorKey={name}
      onChange={(changes) =>
        Object.entries(changes).forEach(([field, limit]) =>
          setFieldValue(`${name}.${field}`, limit),
        )
      }
    />
  );
}

function getLimitTexts(): Record<
  HttpParameterLimitField,
  { label: string; placeholder: string; min?: number }
> {
  return {
    min: { label: t`Minimum`, placeholder: t`No minimum` },
    max: { label: t`Maximum`, placeholder: t`No maximum` },
    max_length: {
      label: t`Maximum length`,
      placeholder: String(DEFAULT_MAX_STRING_LENGTH),
      min: 1,
    },
    min_items: { label: t`Minimum items`, placeholder: t`No minimum`, min: 0 },
    max_items: {
      label: t`Maximum items`,
      placeholder: String(DEFAULT_MAX_LIST_ITEMS),
      min: 0,
    },
  };
}
