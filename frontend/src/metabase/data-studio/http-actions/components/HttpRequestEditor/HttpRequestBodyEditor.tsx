import { EditorState } from "@codemirror/state";
import { EditorView } from "@codemirror/view";
import { useMemo } from "react";
import { useLatest } from "react-use";
import { match } from "ts-pattern";
import { t } from "ttag";

import { CodeEditor } from "metabase/common/components/CodeEditor";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Card, Select, Text } from "metabase/ui";

import {
  type HttpActionBodyType,
  type HttpActionErrors,
  type HttpRequestDraft,
  getErrorMessages,
} from "../../hooks/use-http-action-draft";
import { HttpActionErrorList } from "../HttpActionErrorList";

import { AddEntryButton, HttpRequestEntryList } from "./HttpRequestEntryList";
import { getPlaceholderCompletionSource } from "./utils";

const JSON_BODY_PLACEHOLDER = '{"deal_id": "{{params.deal_id}}"}';
const BODY_KEY = "http_action.request.body";

type HttpRequestBodyEditorProps = {
  request: HttpRequestDraft;
  placeholderOptions: readonly string[];
  errors: HttpActionErrors;
  readOnly: boolean;
  onChange: (request: HttpRequestDraft) => void;
};

export function HttpRequestBodyEditor({
  request,
  placeholderOptions,
  errors,
  readOnly,
  onChange,
}: HttpRequestBodyEditorProps) {
  const isGet = request.method === "GET";
  const canAddFormField = !readOnly && request.bodyType === "form";

  return (
    <TitleSection
      label={t`Body`}
      withCard={false}
      asRegion
      description={getBodyDescription(request.bodyType)}
      actions={
        <>
          {canAddFormField && (
            <AddEntryButton
              label={t`Add form field`}
              entries={request.formBody}
              onChange={(formBody) => onChange({ ...request, formBody })}
            />
          )}
          <Select
            w="8rem"
            data={getBodyTypeOptions()}
            value={request.bodyType}
            disabled={readOnly || isGet}
            allowDeselect={false}
            aria-label={t`Body type`}
            onChange={(bodyType) => onChange({ ...request, bodyType })}
          />
        </>
      }
    >
      {match(request.bodyType)
        .with("json", () => (
          <TemplateCodeEditor
            value={request.jsonBody}
            label={t`JSON body`}
            language="json"
            placeholder={JSON_BODY_PLACEHOLDER}
            placeholderOptions={placeholderOptions}
            readOnly={readOnly}
            onChange={(jsonBody) => onChange({ ...request, jsonBody })}
          />
        ))
        .with("form", () => (
          <HttpRequestEntryList
            entries={request.formBody}
            errorKey={BODY_KEY}
            errors={errors}
            nameLabel={t`Form field name`}
            valueLabel={t`Form field value`}
            namePlaceholder="note"
            valuePlaceholder="{{params.note}}"
            emptyMessage={t`No form fields`}
            placeholderOptions={placeholderOptions}
            readOnly={readOnly}
            onChange={(formBody) => onChange({ ...request, formBody })}
          />
        ))
        .with("text", () => (
          <TemplateCodeEditor
            value={request.textBody}
            label={t`Text body`}
            placeholderOptions={placeholderOptions}
            readOnly={readOnly}
            onChange={(textBody) => onChange({ ...request, textBody })}
          />
        ))
        .with("none", () => (
          <Text c="text-secondary">
            {isGet ? t`A GET request can't have a body.` : t`No body`}
          </Text>
        ))
        .exhaustive()}
      <HttpActionErrorList
        messages={getErrorMessages(errors, BODY_KEY, { withRows: false })}
      />
    </TitleSection>
  );
}

function getBodyTypeOptions(): { value: HttpActionBodyType; label: string }[] {
  return [
    { value: "json", label: t`JSON` },
    { value: "form", label: t`Form` },
    { value: "text", label: t`Text` },
    { value: "none", label: t`None` },
  ];
}

function getBodyDescription(bodyType: HttpActionBodyType) {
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

type TemplateCodeEditorProps = {
  value: string;
  label: string;
  language?: "json";
  placeholder?: string;
  placeholderOptions: readonly string[];
  readOnly: boolean;
  onChange: (value: string) => void;
};

function TemplateCodeEditor({
  value,
  label,
  language,
  placeholder,
  placeholderOptions,
  readOnly,
  onChange,
}: TemplateCodeEditorProps) {
  // read when a completion is asked for, so new options don't reconfigure the editor
  const placeholderOptionsRef = useLatest(placeholderOptions);
  const extensions = useMemo(
    () => [
      EditorView.theme({ "&": { minHeight: "8rem" } }),
      EditorView.contentAttributes.of({ "aria-label": label }),
      EditorState.languageData.of(() => [
        {
          autocomplete: getPlaceholderCompletionSource(
            () => placeholderOptionsRef.current,
          ),
        },
      ]),
    ],
    [label, placeholderOptionsRef],
  );

  return (
    <Card p={0} shadow="none" withBorder>
      <CodeEditor
        value={value}
        // the content attribute labels the editable element, this one the editor as a whole
        aria-label={label}
        placeholder={placeholder}
        language={language}
        extensions={extensions}
        readOnly={readOnly}
        onChange={onChange}
      />
    </Card>
  );
}
