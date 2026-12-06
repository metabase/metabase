import { EditorState, type Extension } from "@codemirror/state";
import { useMemo } from "react";
import { useLatest } from "react-use";
import { match } from "ts-pattern";
import { t } from "ttag";

import { Text } from "metabase/ui";

import {
  type BodyType,
  FORM_KEY,
  type RequestValues,
} from "../../hooks/use-http-request-form";
import {
  AddRowButton,
  CodeField,
  ErrorList,
  FormSection,
  SelectField,
} from "../HttpActionForm";

import { EMPTY_ROW, HttpRequestEntryList } from "./HttpRequestEntryList";
import { getPlaceholderCompletionSource } from "./utils";

const JSON_BODY_PLACEHOLDER = '{"deal_id": "{{params.deal_id}}"}';
const BODY_KEY = "http_action.request.body";

type HttpRequestBodyEditorProps = {
  request: RequestValues;
  placeholderOptions: readonly string[];
};

export function HttpRequestBodyEditor({
  request: { method, body },
  placeholderOptions,
}: HttpRequestBodyEditorProps) {
  const completion = usePlaceholderCompletion(placeholderOptions);
  const isGet = method === "GET";
  const bodyTypes = getBodyTypes();

  return (
    <FormSection
      label={t`Body`}
      description={bodyTypes[body.type].description}
      actions={
        <>
          {body.type === "form" && (
            <AddRowButton
              name={FORM_KEY}
              row={EMPTY_ROW}
              label={t`Add form field`}
            />
          )}
          <SelectField
            name={`${BODY_KEY}.type`}
            w="8rem"
            data={Object.entries(bodyTypes).map(([value, { label }]) => ({
              value,
              label,
            }))}
            disabled={isGet}
            allowDeselect={false}
            aria-label={t`Body type`}
          />
        </>
      }
    >
      {match(body.type)
        .with("json", () => (
          <CodeField
            name={`${BODY_KEY}.json`}
            label={t`JSON body`}
            language="json"
            placeholder={JSON_BODY_PLACEHOLDER}
            extensions={completion}
          />
        ))
        .with("form", () => (
          <HttpRequestEntryList
            name={FORM_KEY}
            nameLabel={t`Form field name`}
            valueLabel={t`Form field value`}
            namePlaceholder="note"
            valuePlaceholder="{{params.note}}"
            emptyMessage={t`No form fields`}
            placeholderOptions={placeholderOptions}
          />
        ))
        .with("text", () => (
          <CodeField
            name={`${BODY_KEY}.text`}
            label={t`Text body`}
            language="text"
            extensions={completion}
          />
        ))
        .with("none", () => (
          <Text c="text-secondary">
            {isGet ? t`A GET request can't have a body.` : t`No body`}
          </Text>
        ))
        .exhaustive()}
      <ErrorList prefix={BODY_KEY} withRows={false} except={[FORM_KEY]} />
    </FormSection>
  );
}

/** A completion of the placeholders being typed, which reads the options when it's asked, so new ones don't reset the editor. */
function usePlaceholderCompletion(
  placeholderOptions: readonly string[],
): Extension[] {
  const placeholderOptionsRef = useLatest(placeholderOptions);
  return useMemo(
    () => [
      EditorState.languageData.of(() => [
        {
          autocomplete: getPlaceholderCompletionSource(
            () => placeholderOptionsRef.current,
          ),
        },
      ]),
    ],
    [placeholderOptionsRef],
  );
}

function getBodyTypes(): Record<
  BodyType,
  { label: string; description?: string }
> {
  return {
    json: {
      label: t`JSON`,
      description: t`Sent as JSON. A value that is only a placeholder keeps its type, so a number stays a number. A missing optional value leaves its key out.`,
    },
    form: { label: t`Form`, description: t`Sent URL-encoded, as a form.` },
    text: { label: t`Text`, description: t`Sent as plain text, as it is.` },
    none: { label: t`None` },
  };
}
