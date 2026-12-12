import { t } from "ttag";

import { FormTextInput } from "metabase/forms";

import { type HttpRequestValueKind, getHttpRequestValueCopy } from "./utils";

type HttpRequestNameInputProps = {
  kind: HttpRequestValueKind;
  /** Whether the value is being created, so that no action can use its name yet. */
  isNew: boolean;
};

/** The name field of a secret or a variable: a new one says how a request uses it, a stored one what renaming breaks. */
export function HttpRequestNameInput({
  kind,
  isNew,
}: HttpRequestNameInputProps) {
  return (
    <FormTextInput
      name="name"
      label={t`Name`}
      description={
        isNew
          ? getHttpRequestValueCopy(kind).usage
          : t`Renaming it breaks the actions that use the old name.`
      }
    />
  );
}
