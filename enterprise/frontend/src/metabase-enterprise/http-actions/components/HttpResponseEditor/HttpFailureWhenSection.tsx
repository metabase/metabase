import { useField, useFormikContext } from "formik";
import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { Alert, Button, Card, Group, Icon, Stack, Text } from "metabase/ui";
import type { HttpActionFailureCondition } from "metabase-types/api";

import {
  type FailureKind,
  type FailureRow,
  type HttpRequestFormValues,
  toFailureRow,
} from "../../hooks/use-http-request-form";
import {
  GRAPHQL_DEFAULT_FAILURE_WHEN,
  SHORT_INPUT_WIDTH,
  getFailureConditionLabel,
} from "../../utils";
import {
  AddRowButton,
  FormRowList,
  FormSection,
  SelectField,
  TextField,
  useFormReadOnly,
} from "../HttpActionForm";

import { ResponsePathField } from "./HttpResponsePathPicker";
import { type PickableResponse, acceptPartialData } from "./utils";

const RESPONSE_KEY = "http_action.response";
const FAILURE_WHEN_KEY = `${RESPONSE_KEY}.failure_when`;

const EMPTY_ROW: FailureRow = { path: "", kind: "has-value", value: "" };

type HttpFailureWhenSectionProps = {
  isGraphqlBody: boolean;
  testResponse: PickableResponse;
  isTestRunStale: boolean;
};

/**
 * The conditions that fail a success status. Without any of the action's own, a GraphQL body's default applies; only
 * No failure conditions writes an empty list, which replaces it with none.
 */
export function HttpFailureWhenSection({
  isGraphqlBody,
  testResponse,
  isTestRunStale,
}: HttpFailureWhenSectionProps) {
  // not the blank rule of a field: undefined and an empty list mean different things here
  const [{ value: rows }, , { setValue }] = useField<FailureRow[] | undefined>(
    FAILURE_WHEN_KEY,
  );
  const { values, setFieldValue } = useFormikContext<HttpRequestFormValues>();
  const readOnly = useFormReadOnly();
  const isGraphqlDefault = isGraphqlBody && rows === undefined;
  const actions = isGraphqlDefault ? (
    <Group gap="sm">
      <Button
        onClick={() => setValue(GRAPHQL_DEFAULT_FAILURE_WHEN.map(toFailureRow))}
      >
        {t`Customize`}
      </Button>
      <Button
        onClick={() =>
          setFieldValue(
            RESPONSE_KEY,
            acceptPartialData(values.http_action.response),
          )
        }
      >
        {t`Accept partial data`}
      </Button>
      <Button onClick={() => setValue([])}>{t`No failure conditions`}</Button>
    </Group>
  ) : (
    <Group gap="sm">
      {isGraphqlBody && (
        <Button onClick={() => setValue(undefined)}>
          {t`Use the GraphQL default`}
        </Button>
      )}
      <AddRowButton
        name={FAILURE_WHEN_KEY}
        row={EMPTY_ROW}
        label={t`Add condition`}
      />
    </Group>
  );

  return (
    <FormSection
      label={t`Failure when`}
      description={getFailureWhenDescription({
        isGraphqlBody,
        canAcceptPartialData: isGraphqlDefault && !readOnly,
      })}
      actions={!readOnly && actions}
    >
      {isGraphqlDefault ? (
        <Stack gap="xs">
          <Text c="text-secondary">{t`The GraphQL default, while the action has no conditions of its own:`}</Text>
          <FailureConditionSummary conditions={GRAPHQL_DEFAULT_FAILURE_WHEN} />
        </Stack>
      ) : (
        <FormRowList<FailureRow>
          name={FAILURE_WHEN_KEY}
          empty={
            <>
              <Card p={0} shadow="none" withBorder>
                <ListEmptyState
                  label={
                    isGraphqlBody
                      ? t`No conditions, not even the GraphQL default. Only the status decides.`
                      : t`No conditions. Only the status decides.`
                  }
                />
              </Card>
              {isGraphqlBody && (
                <Alert color="warning" icon={<Icon name="warning" />}>
                  {t`A response with errors counts as a success.`}
                </Alert>
              )}
            </>
          }
          renderRow={(row, key) => (
            <>
              <ResponsePathField
                name={`${key}.path`}
                flex={1}
                maw={SHORT_INPUT_WIDTH}
                placeholder="ok"
                aria-label={t`Condition path`}
                response={testResponse}
                isStale={isTestRunStale}
              />
              <SelectField
                name={`${key}.kind`}
                w="12rem"
                data={getConditionKindOptions()}
                allowDeselect={false}
                aria-label={t`Condition type`}
              />
              {row.kind === "equals" && (
                <TextField
                  name={`${key}.value`}
                  errorKey={`${key}.equals`}
                  flex={1}
                  maw={SHORT_INPUT_WIDTH}
                  placeholder="false"
                  aria-label={t`Condition value`}
                />
              )}
            </>
          )}
          // removing the rows of its own puts a GraphQL default back
          onRemove={(index) => {
            const rest = (rows ?? []).filter((_row, i) => i !== index);
            setValue(rest.length > 0 ? rest : undefined);
          }}
        />
      )}
    </FormSection>
  );
}

type FailureWhenDescriptionOpts = {
  isGraphqlBody: boolean;
  /** Whether the Accept partial data button shows. */
  canAcceptPartialData: boolean;
};

function getFailureWhenDescription({
  isGraphqlBody,
  canAcceptPartialData,
}: FailureWhenDescriptionOpts): string {
  const description = t`A success status still fails when one of these matches.`;
  if (!isGraphqlBody) {
    return description;
  }
  const partialDataHelp = canAcceptPartialData
    ? t`Accept partial data fails only when no data came, and adds an errors result field so the app sees what failed.`
    : t`To accept partial data, fail only when data is missing or null, and add an errors result field so the app sees what failed.`;
  return [
    description,
    t`For a GraphQL body, a response with errors fails by default. Conditions of the action's own replace the default, so they drop the errors check unless they list it.`,
    partialDataHelp,
    t`For a nullable root field, use its path instead, such as data.projects.`,
  ].join(" ");
}

function getConditionKindOptions(): { value: FailureKind; label: string }[] {
  return [
    { value: "has-value", label: t`has a value` },
    { value: "equals", label: t`equals` },
    { value: "absent", label: t`is missing or null` },
  ];
}

type FailureConditionSummaryProps = {
  conditions: readonly HttpActionFailureCondition[];
};

export function FailureConditionSummary({
  conditions,
}: FailureConditionSummaryProps) {
  return (
    <Card p="md" shadow="none" withBorder>
      <Stack gap="xs">
        {conditions.map((condition, index) => (
          <Text key={index}>{getFailureConditionLabel(condition)}</Text>
        ))}
      </Stack>
    </Card>
  );
}
