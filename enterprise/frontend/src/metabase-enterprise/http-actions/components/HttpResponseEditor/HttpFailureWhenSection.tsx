import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import {
  ActionIcon,
  Alert,
  Button,
  Card,
  Group,
  Icon,
  Select,
  Stack,
  Text,
  TextInput,
} from "metabase/ui";
import type { HttpActionFailureCondition } from "metabase-types/api";

import {
  type HttpActionErrors,
  type HttpFailureConditionDraft,
  type HttpFailureConditionKind,
  getErrorMessages,
  getFailureConditionDraft,
} from "../../hooks/use-http-action-draft";
import {
  GRAPHQL_DEFAULT_FAILURE_WHEN,
  SHORT_INPUT_WIDTH,
  getFailureConditionLabel,
} from "../../utils";
import { HttpActionErrorList } from "../HttpActionErrorList";

import { HttpResponsePathPicker } from "./HttpResponsePathPicker";
import type { PickableResponse } from "./utils";

const FAILURE_WHEN_KEY = "http_action.response.failure_when";

const EMPTY_CONDITION: HttpFailureConditionDraft = {
  path: "",
  kind: "has-value",
  value: "",
};

type HttpFailureWhenSectionProps = {
  /** Undefined while the action has none of its own. */
  conditions: HttpFailureConditionDraft[] | undefined;
  isGraphqlBody: boolean;
  testResponse: PickableResponse;
  isTestRunStale: boolean;
  errors: HttpActionErrors;
  readOnly: boolean;
  onChange: (conditions: HttpFailureConditionDraft[] | undefined) => void;
  onAcceptPartialData: () => void;
};

export function HttpFailureWhenSection({
  conditions,
  isGraphqlBody,
  testResponse,
  isTestRunStale,
  errors,
  readOnly,
  onChange,
  onAcceptPartialData,
}: HttpFailureWhenSectionProps) {
  const isGraphqlDefault = isGraphqlBody && conditions === undefined;
  const handleRowsChange = (rows: HttpFailureConditionDraft[]) =>
    // removing the rows of its own puts a GraphQL default back; only No failure conditions writes an empty list
    onChange(rows.length === 0 ? undefined : rows);

  return (
    <TitleSection
      withCard={false}
      asRegion
      label={t`Failure when`}
      description={getFailureWhenDescription({
        isGraphqlBody,
        canAcceptPartialData: isGraphqlDefault && !readOnly,
      })}
      actions={
        !readOnly && (
          <HttpFailureWhenActions
            conditions={conditions}
            isGraphqlBody={isGraphqlBody}
            onChange={onChange}
            onAcceptPartialData={onAcceptPartialData}
          />
        )
      }
    >
      {isGraphqlDefault ? (
        <Stack gap="xs">
          <Text c="text-secondary">{t`The GraphQL default, while the action has no conditions of its own:`}</Text>
          <FailureConditionSummary conditions={GRAPHQL_DEFAULT_FAILURE_WHEN} />
        </Stack>
      ) : (
        <HttpFailureConditionList
          conditions={conditions ?? []}
          isGraphqlBody={isGraphqlBody}
          testResponse={testResponse}
          isTestRunStale={isTestRunStale}
          errors={errors}
          readOnly={readOnly}
          onChange={handleRowsChange}
        />
      )}
      <HttpActionErrorList
        messages={getErrorMessages(errors, FAILURE_WHEN_KEY, {
          withRows: false,
        })}
      />
    </TitleSection>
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

type HttpFailureWhenActionsProps = Pick<
  HttpFailureWhenSectionProps,
  "conditions" | "isGraphqlBody" | "onChange" | "onAcceptPartialData"
>;

function HttpFailureWhenActions({
  conditions,
  isGraphqlBody,
  onChange,
  onAcceptPartialData,
}: HttpFailureWhenActionsProps) {
  if (conditions === undefined && isGraphqlBody) {
    return (
      <Group gap="sm">
        <Button
          onClick={() =>
            onChange(GRAPHQL_DEFAULT_FAILURE_WHEN.map(getFailureConditionDraft))
          }
        >
          {t`Customize`}
        </Button>
        <Button onClick={onAcceptPartialData}>{t`Accept partial data`}</Button>
        <Button onClick={() => onChange([])}>{t`No failure conditions`}</Button>
      </Group>
    );
  }
  return (
    <Group gap="sm">
      {isGraphqlBody && (
        <Button onClick={() => onChange(undefined)}>
          {t`Use the GraphQL default`}
        </Button>
      )}
      <Button
        leftSection={<Icon name="add" />}
        onClick={() => onChange([...(conditions ?? []), EMPTY_CONDITION])}
      >
        {t`Add condition`}
      </Button>
    </Group>
  );
}

function getConditionKindOptions(): {
  value: HttpFailureConditionKind;
  label: string;
}[] {
  return [
    { value: "has-value", label: t`has a value` },
    { value: "equals", label: t`equals` },
    { value: "absent", label: t`is missing or null` },
  ];
}

type HttpFailureConditionListProps = {
  conditions: HttpFailureConditionDraft[];
  isGraphqlBody: boolean;
  testResponse: PickableResponse;
  isTestRunStale: boolean;
  errors: HttpActionErrors;
  readOnly: boolean;
  onChange: (conditions: HttpFailureConditionDraft[]) => void;
};

function HttpFailureConditionList({
  conditions,
  isGraphqlBody,
  testResponse,
  isTestRunStale,
  errors,
  readOnly,
  onChange,
}: HttpFailureConditionListProps) {
  const handleConditionChange = (
    index: number,
    condition: HttpFailureConditionDraft,
  ) =>
    onChange(conditions.map((other, i) => (i === index ? condition : other)));

  if (conditions.length === 0) {
    return (
      <Stack gap="sm">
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
      </Stack>
    );
  }

  return (
    <Stack gap="sm">
      {conditions.map((condition, index) => {
        const key = `${FAILURE_WHEN_KEY}[${index}]`;
        return (
          <Group key={index} gap="sm" wrap="nowrap" align="flex-start">
            <TextInput
              flex={1}
              maw={SHORT_INPUT_WIDTH}
              value={condition.path}
              placeholder="ok"
              error={errors[`${key}.path`]}
              disabled={readOnly}
              aria-label={t`Condition path`}
              rightSectionPointerEvents="all"
              rightSection={
                <HttpResponsePathPicker
                  response={testResponse}
                  isStale={isTestRunStale}
                  disabled={readOnly}
                  onPick={(path) =>
                    handleConditionChange(index, { ...condition, path })
                  }
                />
              }
              onChange={(event) =>
                handleConditionChange(index, {
                  ...condition,
                  path: event.target.value,
                })
              }
            />
            <Select
              w="12rem"
              data={getConditionKindOptions()}
              value={condition.kind}
              allowDeselect={false}
              disabled={readOnly}
              aria-label={t`Condition type`}
              onChange={(kind) =>
                handleConditionChange(index, { ...condition, kind })
              }
            />
            {condition.kind === "equals" && (
              <TextInput
                flex={1}
                maw={SHORT_INPUT_WIDTH}
                value={condition.value}
                placeholder="false"
                error={errors[`${key}.equals`]}
                disabled={readOnly}
                aria-label={t`Condition value`}
                onChange={(event) =>
                  handleConditionChange(index, {
                    ...condition,
                    value: event.target.value,
                  })
                }
              />
            )}
            {!readOnly && (
              <ActionIcon
                variant="subtle"
                aria-label={t`Remove`}
                onClick={() =>
                  onChange(conditions.filter((_condition, i) => i !== index))
                }
              >
                <Icon name="close" />
              </ActionIcon>
            )}
          </Group>
        );
      })}
    </Stack>
  );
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
