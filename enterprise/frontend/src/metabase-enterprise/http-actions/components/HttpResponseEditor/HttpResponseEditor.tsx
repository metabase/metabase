import { useFormikContext } from "formik";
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
  Stack,
  Text,
} from "metabase/ui";
import type { ActionTestResult } from "metabase-types/api";

import type {
  HttpRequestFormValues,
  ResultFieldType,
  ResultRow,
} from "../../hooks/use-http-request-form";
import { GRAPHQL_DEFAULT_ERROR_MESSAGE, SHORT_INPUT_WIDTH } from "../../utils";
import {
  ErrorList,
  SelectField,
  TagsField,
  TextField,
  useFormReadOnly,
  useRows,
} from "../HttpActionForm";

import { HttpCacheSection } from "./HttpCacheSection";
import { HttpFailureWhenSection } from "./HttpFailureWhenSection";
import { HttpResponsePathPicker } from "./HttpResponsePathPicker";
import { type PickableResponse, getPickableResponse } from "./utils";

const MIN_STATUS = 100;
const MAX_STATUS = 599;

const EMPTY_RESULT_ROW: ResultRow = {
  name: "",
  path: "",
  type: "string",
  values: [],
};

const RESPONSE_KEY = "http_action.response";
const SUCCESS_STATUS_KEY = `${RESPONSE_KEY}.success_status`;
const RESULT_KEY = `${RESPONSE_KEY}.result`;

const PATH_EXAMPLES = "error.message, errors[0].text, error['detail.text']";

type HttpResponseEditorProps = {
  /** The last test that ran, whose response a result field's path can be picked from. */
  testRun: ActionTestResult | undefined;
  isTestRunStale: boolean;
  /** Shown beside the Cache field: what can be done with the saved action's cache. */
  cacheActions?: ReactNode;
};

/** The response of the `http_action` of the form it's in, whose request's GraphQL body sets defaults it doesn't. */
export function HttpResponseEditor({
  testRun,
  isTestRunStale,
  cacheActions,
}: HttpResponseEditorProps) {
  const { values } = useFormikContext<HttpRequestFormValues>();
  const { request, response } = values.http_action;
  const readOnly = useFormReadOnly();
  const { add } = useRows<ResultRow>(RESULT_KEY);
  const isGraphqlBody = request.body.type === "graphql";
  const testResponse = useMemo(() => getPickableResponse(testRun), [testRun]);

  return (
    <Stack gap="2.5rem" data-testid="http-response-editor">
      <TitleSection
        withCard={false}
        asRegion
        label={t`Success statuses`}
        description={t`The statuses that count as success. With none, any 2xx does.`}
      >
        <TagsField<number>
          name={SUCCESS_STATUS_KEY}
          maw={SHORT_INPUT_WIDTH}
          placeholder={
            (response.success_status ?? []).length === 0 ? t`Any 2xx` : ""
          }
          parse={parseStatus}
          aria-label={t`Success statuses`}
        />
        <ErrorList
          prefix={SUCCESS_STATUS_KEY}
          fieldKeys={[SUCCESS_STATUS_KEY]}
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
        <TextField
          name={`${RESPONSE_KEY}.error_message`}
          maw={SHORT_INPUT_WIDTH}
          placeholder={
            isGraphqlBody ? GRAPHQL_DEFAULT_ERROR_MESSAGE : "error.message"
          }
          aria-label={t`Error message path`}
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
              onClick={() => add(EMPTY_RESULT_ROW)}
            >
              {t`Add field`}
            </Button>
          )
        }
      >
        <ResultRowList
          testResponse={testResponse}
          isTestRunStale={isTestRunStale}
        />
        <ErrorList prefix={RESULT_KEY} withRows={false} />
      </TitleSection>
      <HttpFailureWhenSection
        isGraphqlBody={isGraphqlBody}
        testResponse={testResponse}
        isTestRunStale={isTestRunStale}
      />
      <HttpCacheSection testRun={testRun} cacheActions={cacheActions} />
    </Stack>
  );
}

/** The status a tag's text stands for: a whole number from 100 to 599. */
function parseStatus(text: string): number | undefined {
  const status = Number(text);
  return Number.isInteger(status) &&
    status >= MIN_STATUS &&
    status <= MAX_STATUS
    ? status
    : undefined;
}

function getResultTypeOptions(): { value: ResultFieldType; label: string }[] {
  return [
    { value: "string", label: t`String` },
    { value: "integer", label: t`Integer` },
    { value: "number", label: t`Number` },
    { value: "boolean", label: t`Boolean` },
    { value: "enum", label: t`Enum` },
    { value: "json", label: t`JSON` },
  ];
}

type ResultRowListProps = {
  testResponse: PickableResponse;
  isTestRunStale: boolean;
};

function ResultRowList({ testResponse, isTestRunStale }: ResultRowListProps) {
  const { rows, remove } = useRows<ResultRow>(RESULT_KEY);
  const { setFieldValue } = useFormikContext<HttpRequestFormValues>();
  const readOnly = useFormReadOnly();

  if (rows.length === 0) {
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
      {rows.map((row, index) => {
        const key = `${RESULT_KEY}[${index}]`;
        return (
          <Stack key={index} gap="xs">
            <Group gap="sm" wrap="nowrap" align="flex-start">
              <TextField
                name={`${key}.name`}
                errorKey={key}
                flex={1}
                placeholder="request_id"
                aria-label={t`Field name`}
              />
              <TextField
                name={`${key}.path`}
                flex={1}
                placeholder={row.name || "data.id"}
                aria-label={t`Field path`}
                rightSectionPointerEvents="all"
                rightSection={
                  <HttpResponsePathPicker
                    response={testResponse}
                    isStale={isTestRunStale}
                    disabled={readOnly}
                    onPick={(path) => setFieldValue(`${key}.path`, path)}
                  />
                }
              />
              <SelectField
                name={`${key}.type`}
                w="10rem"
                data={getResultTypeOptions()}
                allowDeselect={false}
                aria-label={t`Field type`}
              />
              {!readOnly && (
                <ActionIcon
                  variant="subtle"
                  aria-label={t`Remove`}
                  onClick={() => remove(index)}
                >
                  <Icon name="close" />
                </ActionIcon>
              )}
            </Group>
            {row.type === "enum" && (
              <TagsField
                name={`${key}.values`}
                placeholder={t`Values`}
                aria-label={t`Field values`}
              />
            )}
          </Stack>
        );
      })}
    </Stack>
  );
}
