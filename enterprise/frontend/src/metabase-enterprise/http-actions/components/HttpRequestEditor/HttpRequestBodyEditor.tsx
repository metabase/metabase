import { EditorState } from "@codemirror/state";
import { EditorView } from "@codemirror/view";
import { useMemo } from "react";
import { useLatest } from "react-use";
import { match } from "ts-pattern";
import { t } from "ttag";

import { CodeEditor } from "metabase/common/components/CodeEditor";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Card, Select, Stack, Text } from "metabase/ui";

import {
  type HttpActionBodyType,
  type HttpActionErrors,
  type HttpRequestDraft,
  getErrorMessages,
  isErrorKeyIn,
} from "../../hooks/use-http-action-draft";
import { HttpActionErrorList } from "../HttpActionErrorList";

import { AddEntryButton, HttpRequestEntryList } from "./HttpRequestEntryList";
import { getPlaceholderCompletionSource } from "./utils";

const JSON_BODY_PLACEHOLDER = '{"deal_id": "{{params.deal_id}}"}';
const GRAPHQL_QUERY_PLACEHOLDER =
  "query Deal($id: ID!) {\n  deal(id: $id) { title }\n}";
const GRAPHQL_VARIABLES_PLACEHOLDER = '{"id": "{{params.deal_id}}"}';
const BODY_KEY = "http_action.request.body";
const QUERY_KEY = `${BODY_KEY}.query`;
const VARIABLES_KEY = `${BODY_KEY}.variables`;
// a constant, as `\{` in a template literal loses its backslash
const ESCAPED_OPEN_BRACES = "\\{{";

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
  // the query's and the variables' errors show under their editors
  const sectionErrors = Object.fromEntries(
    Object.entries(errors).filter(
      ([key]) =>
        !isErrorKeyIn(key, QUERY_KEY) && !isErrorKeyIn(key, VARIABLES_KEY),
    ),
  );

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
          <BodyCodeEditor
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
          <BodyCodeEditor
            value={request.textBody}
            label={t`Text body`}
            placeholderOptions={placeholderOptions}
            readOnly={readOnly}
            onChange={(textBody) => onChange({ ...request, textBody })}
          />
        ))
        .with("graphql", () => (
          <Stack gap="md">
            <Stack gap="xs">
              <Text fw="bold">{t`Query`}</Text>
              <BodyCodeEditor
                value={request.graphqlQuery}
                label={t`GraphQL query`}
                placeholder={GRAPHQL_QUERY_PLACEHOLDER}
                readOnly={readOnly}
                onChange={(graphqlQuery) =>
                  onChange({ ...request, graphqlQuery })
                }
              />
              <HttpActionErrorList
                messages={getErrorMessages(errors, QUERY_KEY)}
              />
            </Stack>
            <Stack gap="xs">
              <Text fw="bold">{t`Variables`}</Text>
              <BodyCodeEditor
                value={request.graphqlVariables}
                label={t`GraphQL variables`}
                language="json"
                placeholder={GRAPHQL_VARIABLES_PLACEHOLDER}
                placeholderOptions={placeholderOptions}
                readOnly={readOnly}
                onChange={(graphqlVariables) =>
                  onChange({ ...request, graphqlVariables })
                }
              />
              <HttpActionErrorList
                messages={getErrorMessages(errors, VARIABLES_KEY)}
              />
            </Stack>
          </Stack>
        ))
        .with("none", () => (
          <Text c="text-secondary">
            {isGet ? t`A GET request can't have a body.` : t`No body`}
          </Text>
        ))
        .exhaustive()}
      <HttpActionErrorList
        messages={getErrorMessages(sectionErrors, BODY_KEY, {
          withRows: false,
        })}
      />
    </TitleSection>
  );
}

function getBodyTypeOptions(): { value: HttpActionBodyType; label: string }[] {
  return [
    { value: "json", label: t`JSON` },
    { value: "form", label: t`Form` },
    { value: "text", label: t`Text` },
    { value: "graphql", label: t`GraphQL` },
    { value: "none", label: t`None` },
  ];
}

function getBodyDescription(bodyType: HttpActionBodyType) {
  const escapeHelp = t`Write ${ESCAPED_OPEN_BRACES} for a literal {{.`;
  return match(bodyType)
    .with(
      "json",
      () =>
        `${t`Sent as JSON. A value that is only a placeholder keeps its type, so a number stays a number. A missing optional value leaves its key out.`} ${escapeHelp}`,
    )
    .with("form", () => `${t`Sent URL-encoded, as a form.`} ${escapeHelp}`)
    .with("text", () => `${t`Sent as plain text, as it is.`} ${escapeHelp}`)
    .with(
      "graphql",
      () =>
        `${t`Sent as JSON. The query is sent as written, so pass values to it as $name variables, which are filled in as a JSON body is.`} ${t`In the variables, write ${ESCAPED_OPEN_BRACES} for a literal {{.`}`,
    )
    .with("none", () => undefined)
    .exhaustive();
}

type BodyCodeEditorProps = {
  value: string;
  label: string;
  language?: "json";
  placeholder?: string;
  /** The placeholders the text completes to; undefined for text that isn't a template, which completes none. */
  placeholderOptions?: readonly string[];
  readOnly: boolean;
  onChange: (value: string) => void;
};

function BodyCodeEditor({
  value,
  label,
  language,
  placeholder,
  placeholderOptions,
  readOnly,
  onChange,
}: BodyCodeEditorProps) {
  // read when a completion is asked for, so new options don't reconfigure the editor
  const placeholderOptionsRef = useLatest(placeholderOptions);
  const isTemplate = placeholderOptions !== undefined;
  const extensions = useMemo(
    () => [
      EditorView.theme({ "&": { minHeight: "8rem" } }),
      EditorView.contentAttributes.of({ "aria-label": label }),
      ...(isTemplate
        ? [
            EditorState.languageData.of(() => [
              {
                autocomplete: getPlaceholderCompletionSource(
                  () => placeholderOptionsRef.current ?? [],
                ),
              },
            ]),
          ]
        : []),
    ],
    [label, isTemplate, placeholderOptionsRef],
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
