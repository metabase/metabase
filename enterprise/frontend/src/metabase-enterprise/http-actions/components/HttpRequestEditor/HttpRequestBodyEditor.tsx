import { EditorState, type Extension } from "@codemirror/state";
import { useMemo } from "react";
import { useLatest } from "react-use";
import { match } from "ts-pattern";
import { t } from "ttag";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Text } from "metabase/ui";

import {
  type BodyType,
  FORM_KEY,
  type RequestValues,
} from "../../hooks/use-http-request-form";
import {
  CodeField,
  ErrorList,
  SelectField,
  useFormReadOnly,
} from "../HttpActionForm";

import { AddEntryButton, HttpRequestEntryList } from "./HttpRequestEntryList";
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
  const readOnly = useFormReadOnly();
  const completion = usePlaceholderCompletion(placeholderOptions);
  const isGet = method === "GET";

  return (
    <TitleSection
      label={t`Body`}
      withCard={false}
      asRegion
      description={getBodyDescription(body.type)}
      actions={
        <>
          {!readOnly && body.type === "form" && (
            <AddEntryButton name={FORM_KEY} label={t`Add form field`} />
          )}
          <SelectField
            name={`${BODY_KEY}.type`}
            w="8rem"
            data={getBodyTypeOptions()}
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
    </TitleSection>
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

function getBodyTypeOptions(): { value: BodyType; label: string }[] {
  return [
    { value: "json", label: t`JSON` },
    { value: "form", label: t`Form` },
    { value: "text", label: t`Text` },
    { value: "none", label: t`None` },
  ];
}

function getBodyDescription(bodyType: BodyType) {
  return match(bodyType)
    .with(
      "json",
      () =>
        t`Sent as JSON. A value that is only a placeholder keeps its type, so a number stays a number. A missing optional value leaves its key out.`,
    )
    .with("form", () => t`Sent URL-encoded, as a form.`)
    .with("text", () => t`Sent as plain text, as it is.`)
    .with("none", () => undefined)
    .exhaustive();
}
