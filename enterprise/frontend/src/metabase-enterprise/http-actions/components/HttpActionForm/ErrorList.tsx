import { Stack, Text } from "metabase/ui";

import { useFormErrors } from "./HttpActionFormFields";
import type { FormErrors } from "./errors";

/** Whether `key` is `prefix` itself or a key under it: `prefix.part` or `prefix[i]`. Every key is under `""`. */
export function isErrorKeyIn(key: string, prefix: string): boolean {
  return (
    prefix === "" ||
    key === prefix ||
    key.startsWith(`${prefix}.`) ||
    key.startsWith(`${prefix}[`)
  );
}

export type ErrorMessagesOptions = {
  /** False to leave out those about one of its rows, `prefix[i]`, which the rows show themselves. */
  withRows?: boolean;
  /** Keys that a field shows, which are left out; a key under one, such as an item's of a list value, isn't. */
  fieldKeys?: readonly string[];
  /** Keys that other sections show, which are left out with the keys under them. */
  except?: readonly string[];
};

/** The messages of `errors` at `prefix` and under it, in the order of `errors`. */
export function getErrorMessages(
  errors: FormErrors,
  prefix: string,
  { withRows = true, fieldKeys = [], except = [] }: ErrorMessagesOptions = {},
): string[] {
  return Object.entries(errors).flatMap(([key, message]) => {
    const isShown =
      isErrorKeyIn(key, prefix) &&
      (withRows || !key.startsWith(`${prefix}[`)) &&
      !fieldKeys.includes(key) &&
      !except.some((shownKey) => isErrorKeyIn(key, shownKey));
    return message !== undefined && isShown ? [message] : [];
  });
}

type ErrorListProps =
  | ({ prefix: string } & ErrorMessagesOptions)
  | { messages: readonly string[] };

/**
 * The form's error messages at `prefix` and under it, or `messages`, such as those no section shows. Nothing while
 * there are none.
 */
export function ErrorList(props: ErrorListProps) {
  const errors = useFormErrors();
  const messages =
    "messages" in props
      ? props.messages
      : getErrorMessages(errors, props.prefix, props);
  if (messages.length === 0) {
    return null;
  }
  return (
    <Stack gap="xs">
      {messages.map((message, index) => (
        <Text key={index} c="feedback-negative">
          {message}
        </Text>
      ))}
    </Stack>
  );
}
