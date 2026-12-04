import { t } from "ttag";

import { Checkbox, MultiSelect, Stack, TagsInput } from "metabase/ui";
import type {
  HttpActionListItemType,
  HttpParameterListValue,
} from "metabase-types/api";

import { SHORT_INPUT_WIDTH, isListItemOfType } from "../../utils";

import { INLINE_INPUT_WRAPPER_ORDER, getDateFormatHint } from "./utils";

type HttpParameterListInputProps = {
  itemType: HttpActionListItemType;
  /** The values an enum item can have. */
  values?: readonly string[];
  value: Readonly<HttpParameterListValue> | undefined;
  label: string;
  description?: string;
  /** What an empty input means. */
  placeholder?: string;
  required?: boolean;
  error: string | undefined;
  disabled: boolean;
  /** Whether it sits in a row with other inputs, so it takes its width instead of only being capped by it. */
  isInline?: boolean;
  /** Called with undefined when the last item is removed. */
  onChange: (value: HttpParameterListValue | undefined) => void;
};

/**
 * An input of a list parameter's value, such as its default: enum items are picked from their values, and other items
 * are typed. A number item's text that isn't one stays as typed, so that it can be shown as an error instead of lost.
 */
export function HttpParameterListInput({
  itemType,
  values = [],
  value = [],
  description,
  isInline = false,
  onChange,
  ...fieldProps
}: HttpParameterListInputProps) {
  const layoutProps = isInline
    ? { w: SHORT_INPUT_WIDTH, inputWrapperOrder: INLINE_INPUT_WRAPPER_ORDER }
    : { maw: SHORT_INPUT_WIDTH };
  const descriptionParts = [description, getDateFormatHint(itemType)].filter(
    (part) => part !== undefined,
  );
  const inputProps = {
    ...fieldProps,
    ...layoutProps,
    description:
      descriptionParts.length > 0 ? descriptionParts.join(" ") : undefined,
    value: value.map(String),
  };
  const handleChange = (texts: string[]) =>
    onChange(
      texts.length > 0
        ? texts.map((text) => parseListItem(text, itemType))
        : undefined,
    );

  return itemType === "enum" ? (
    <MultiSelect {...inputProps} data={values} onChange={handleChange} />
  ) : (
    // an item can hold a comma, as a name or a decimal comma does, so only Enter and blur end one
    <TagsInput {...inputProps} splitChars={[]} onChange={handleChange} />
  );
}

type HttpParameterListDefaultInputProps = Readonly<
  HttpParameterListInputProps & {
    /** Off where an input without items already means an empty list. */
    withEmptyListCheckbox?: boolean;
  }
>;

/**
 * Removing the last item leaves no default, as clearing a scalar's does, so an empty list is set with a checkbox under
 * the input, which shows while it holds no items.
 */
export function HttpParameterListDefaultInput({
  value,
  placeholder,
  disabled,
  withEmptyListCheckbox = true,
  onChange,
  ...inputProps
}: HttpParameterListDefaultInputProps) {
  const isEmptyList = value !== undefined && value.length === 0;
  const hasItems = value !== undefined && value.length > 0;

  return (
    <Stack gap="xs">
      <HttpParameterListInput
        {...inputProps}
        value={value}
        placeholder={isEmptyList ? t`Empty list` : placeholder}
        disabled={disabled}
        onChange={onChange}
      />
      {withEmptyListCheckbox && !hasItems && (
        <Checkbox
          label={t`Default to an empty list`}
          checked={isEmptyList}
          disabled={disabled}
          onChange={(event) =>
            onChange(event.currentTarget.checked ? [] : undefined)
          }
        />
      )}
    </Stack>
  );
}

/** `text` as an item of `itemType`: the number in it for a number item, else the text as typed. */
function parseListItem(
  text: string,
  itemType: HttpActionListItemType,
): string | number {
  const number = Number(text);
  return isListItemOfType(number, itemType) ? number : text;
}
