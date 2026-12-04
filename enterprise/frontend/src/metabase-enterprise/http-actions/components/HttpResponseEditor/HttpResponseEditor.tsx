import { type ReactNode, useMemo } from "react";
import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import {
  ActionIcon,
  Button,
  Card,
  Group,
  Icon,
  Select,
  Stack,
  TagsInput,
  Text,
  TextInput,
} from "metabase/ui";
import type { ActionTestResult } from "metabase-types/api";

import {
  type HttpActionErrors,
  type HttpRequestDraft,
  type HttpResponseDraft,
  type HttpResultFieldDraft,
  type HttpResultFieldDraftType,
  getErrorMessages,
} from "../../hooks/use-http-action-draft";
import { GRAPHQL_DEFAULT_ERROR_MESSAGE, SHORT_INPUT_WIDTH } from "../../utils";
import { HttpActionErrorList } from "../HttpActionErrorList";

import { HttpCacheSection } from "./HttpCacheSection";
import { HttpFailureWhenSection } from "./HttpFailureWhenSection";
import { HttpResponsePathPicker } from "./HttpResponsePathPicker";
import {
  type PickableResponse,
  acceptPartialData,
  getPickableResponse,
} from "./utils";

const MIN_STATUS = 100;
const MAX_STATUS = 599;

const EMPTY_RESULT_FIELD: HttpResultFieldDraft = {
  name: "",
  path: "",
  type: "string",
  values: [],
};

const RESULT_KEY = "http_action.response.result";

const PATH_EXAMPLES = "error.message, errors[0].text, error['detail.text']";

type HttpResponseEditorProps = {
  response: HttpResponseDraft;
  /** The request, whose GraphQL body's defaults apply to what the response doesn't set, and which may refuse a cache. */
  request: HttpRequestDraft;
  /** The last test that ran, whose response a result field's path can be picked from. */
  testRun: ActionTestResult | undefined;
  isTestRunStale: boolean;
  errors: HttpActionErrors;
  readOnly: boolean;
  /** Shown beside the Cache field: what can be done with the saved action's cache. */
  cacheActions?: ReactNode;
  onChange: (response: HttpResponseDraft) => void;
};

export function HttpResponseEditor({
  response,
  request,
  testRun,
  isTestRunStale,
  errors,
  readOnly,
  cacheActions,
  onChange,
}: HttpResponseEditorProps) {
  const isGraphqlBody = request.bodyType === "graphql";
  const testResponse = useMemo(() => getPickableResponse(testRun), [testRun]);
  const handleSuccessStatusChange = (values: string[]) => {
    const statuses = values.map(Number).filter(isStatus);
    onChange({ ...response, successStatus: statuses });
  };

  return (
    <Stack gap="2.5rem" data-testid="http-response-editor">
      <TitleSection
        withCard={false}
        asRegion
        label={t`Success statuses`}
        description={t`The statuses that count as success. With none, any 2xx does.`}
      >
        <TagsInput
          maw={SHORT_INPUT_WIDTH}
          value={response.successStatus.map(String)}
          placeholder={response.successStatus.length === 0 ? t`Any 2xx` : ""}
          disabled={readOnly}
          aria-label={t`Success statuses`}
          onChange={handleSuccessStatusChange}
        />
        <HttpActionErrorList
          messages={getErrorMessages(
            errors,
            "http_action.response.success_status",
          )}
        />
      </TitleSection>
      <TitleSection
        withCard={false}
        asRegion
        label={t`Error message`}
        description={
          isGraphqlBody
            ? t`Where the message is in an error response, which the app shows: ${PATH_EXAMPLES}. Without one, it's ${GRAPHQL_DEFAULT_ERROR_MESSAGE}, as for any GraphQL body.`
            : t`Where the message is in an error response, which the app shows: ${PATH_EXAMPLES}. Without one, a short text response is shown as it is.`
        }
      >
        <TextInput
          maw={SHORT_INPUT_WIDTH}
          value={response.errorMessage}
          placeholder={
            isGraphqlBody ? GRAPHQL_DEFAULT_ERROR_MESSAGE : "error.message"
          }
          disabled={readOnly}
          aria-label={t`Error message path`}
          onChange={(event) =>
            onChange({ ...response, errorMessage: event.target.value })
          }
        />
        <HttpActionErrorList
          messages={getErrorMessages(
            errors,
            "http_action.response.error_message",
          )}
        />
      </TitleSection>
      <TitleSection
        withCard={false}
        asRegion
        label={t`Result`}
        description={t`The fields of a successful response that reach the app. Nothing else of the response does. A field without a path is the top-level field of its name.`}
        actions={
          !readOnly && (
            <Button
              leftSection={<Icon name="add" />}
              onClick={() =>
                onChange({
                  ...response,
                  result: [...response.result, EMPTY_RESULT_FIELD],
                })
              }
            >
              {t`Add field`}
            </Button>
          )
        }
      >
        <HttpResultFieldList
          fields={response.result}
          testResponse={testResponse}
          isTestRunStale={isTestRunStale}
          errors={errors}
          readOnly={readOnly}
          onChange={(result) => onChange({ ...response, result })}
        />
        <HttpActionErrorList
          messages={getErrorMessages(errors, RESULT_KEY, { withRows: false })}
        />
      </TitleSection>
      <HttpFailureWhenSection
        conditions={response.failureWhen}
        isGraphqlBody={isGraphqlBody}
        testResponse={testResponse}
        isTestRunStale={isTestRunStale}
        errors={errors}
        readOnly={readOnly}
        onChange={(failureWhen) => onChange({ ...response, failureWhen })}
        onAcceptPartialData={() => onChange(acceptPartialData(response))}
      />
      <HttpCacheSection
        ttlSeconds={response.cacheTtlSeconds}
        request={request}
        testRun={testRun}
        errors={errors}
        readOnly={readOnly}
        cacheActions={cacheActions}
        onChange={(cacheTtlSeconds) =>
          onChange({ ...response, cacheTtlSeconds })
        }
      />
    </Stack>
  );
}

function isStatus(value: number) {
  return Number.isInteger(value) && value >= MIN_STATUS && value <= MAX_STATUS;
}

function getResultTypeOptions(): {
  value: HttpResultFieldDraftType;
  label: string;
}[] {
  return [
    { value: "string", label: t`String` },
    { value: "integer", label: t`Integer` },
    { value: "number", label: t`Number` },
    { value: "boolean", label: t`Boolean` },
    { value: "enum", label: t`Enum` },
    { value: "json", label: t`JSON` },
  ];
}

type HttpResultFieldListProps = {
  fields: HttpResultFieldDraft[];
  testResponse: PickableResponse;
  isTestRunStale: boolean;
  errors: HttpActionErrors;
  readOnly: boolean;
  onChange: (fields: HttpResultFieldDraft[]) => void;
};

function HttpResultFieldList({
  fields,
  testResponse,
  isTestRunStale,
  errors,
  readOnly,
  onChange,
}: HttpResultFieldListProps) {
  const handleFieldChange = (index: number, field: HttpResultFieldDraft) => {
    onChange(fields.map((other, i) => (i === index ? field : other)));
  };

  if (fields.length === 0) {
    return (
      <Card p={0} shadow="none" withBorder>
        <ListEmptyState
          label={t`No result fields. The app gets an empty result.`}
        />
      </Card>
    );
  }

  return (
    <Stack gap="sm">
      <Group gap="sm" wrap="nowrap" pr={readOnly ? 0 : "2rem"}>
        <Text flex={1} fw="bold">{t`Name`}</Text>
        <Text flex={1} fw="bold">{t`Path`}</Text>
        <Text w="10rem" fw="bold">{t`Type`}</Text>
      </Group>
      {fields.map((field, index) => (
        <Stack key={index} gap="xs">
          <Group gap="sm" wrap="nowrap" align="flex-start">
            <TextInput
              flex={1}
              value={field.name}
              placeholder="request_id"
              error={errors[`${RESULT_KEY}[${index}]`]}
              disabled={readOnly}
              aria-label={t`Field name`}
              onChange={(event) =>
                handleFieldChange(index, { ...field, name: event.target.value })
              }
            />
            <TextInput
              flex={1}
              value={field.path}
              placeholder={field.name || "data.id"}
              disabled={readOnly}
              aria-label={t`Field path`}
              rightSectionPointerEvents="all"
              rightSection={
                <HttpResponsePathPicker
                  response={testResponse}
                  isStale={isTestRunStale}
                  disabled={readOnly}
                  onPick={(path) =>
                    handleFieldChange(index, { ...field, path })
                  }
                />
              }
              onChange={(event) =>
                handleFieldChange(index, { ...field, path: event.target.value })
              }
            />
            <Select
              w="10rem"
              data={getResultTypeOptions()}
              value={field.type}
              allowDeselect={false}
              disabled={readOnly}
              aria-label={t`Field type`}
              onChange={(type) => handleFieldChange(index, { ...field, type })}
            />
            {!readOnly && (
              <ActionIcon
                variant="subtle"
                aria-label={t`Remove`}
                onClick={() =>
                  onChange(fields.filter((_field, i) => i !== index))
                }
              >
                <Icon name="close" />
              </ActionIcon>
            )}
          </Group>
          {field.type === "enum" && (
            <TagsInput
              value={field.values}
              placeholder={t`Values`}
              disabled={readOnly}
              aria-label={t`Field values`}
              onChange={(values) =>
                handleFieldChange(index, { ...field, values })
              }
            />
          )}
        </Stack>
      ))}
    </Stack>
  );
}
