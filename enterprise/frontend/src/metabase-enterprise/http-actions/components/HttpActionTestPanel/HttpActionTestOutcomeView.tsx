import type { ReactNode } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Alert, Code, Group, Icon, Stack, Text } from "metabase/ui";
import type {
  ActionTestResult,
  HttpActionFailureCondition,
} from "metabase-types/api";

import type { HttpActionTestOutcome } from "./types";
import { getFailedConditionMessage, getRefusedTestError } from "./utils";

const BODY_MAX_HEIGHT = "30rem";

type HttpActionTestOutcomeViewProps = {
  outcome: HttpActionTestOutcome;
};

export function HttpActionTestOutcomeView({
  outcome,
}: HttpActionTestOutcomeViewProps) {
  return match(outcome)
    .with({ type: "run" }, ({ run, failureWhen }) => (
      <HttpActionTestRunView run={run} failureWhen={failureWhen} />
    ))
    .with({ type: "refused" }, ({ error }) => (
      <HttpActionTestJsonSection
        label={t`Error`}
        description={t`The test endpoint refused the test.`}
        content={getRefusedTestError(error)}
      />
    ))
    .exhaustive();
}

type HttpActionTestRunViewProps = {
  run: ActionTestResult;
  failureWhen: readonly HttpActionFailureCondition[];
};

function HttpActionTestRunView({
  run: { request, response, result, error },
  failureWhen,
}: HttpActionTestRunViewProps) {
  const failedCondition = error?.["failure-condition"];
  return (
    <>
      <TitleSection
        withCard={false}
        asRegion
        label={t`Request`}
        description={t`As it was sent, with secrets masked.`}
      >
        <Stack gap="md">
          <Code block>{`${request.method} ${request.url}`}</Code>
          <HttpActionTestHeaders headers={request.headers} />
          <HttpActionTestBody body={request.body} />
        </Stack>
      </TitleSection>
      <TitleSection
        withCard={false}
        asRegion
        label={t`Raw response`}
        description={t`As it arrived, with secrets masked. The app never sees it.`}
      >
        {response !== undefined ? (
          <Stack gap="md">
            <Group gap="sm">
              <Text fw="bold">{t`Status`}</Text>
              <Text>{response.status}</Text>
            </Group>
            {response.truncated && (
              <Alert color="warning" icon={<Icon name="warning" />}>
                {t`The response is over 1 MB, so only its first 1 MB shows.`}
              </Alert>
            )}
            <HttpActionTestHeaders headers={response.headers} />
            <HttpActionTestBody body={response.body} />
          </Stack>
        ) : (
          <Text c="text-secondary">{t`No response arrived.`}</Text>
        )}
      </TitleSection>
      <HttpActionTestJsonSection
        label={t`What the app gets`}
        description={
          error !== undefined
            ? t`The request failed, and the app gets this error.`
            : t`The result fields of the response.`
        }
        content={error ?? result ?? {}}
      >
        {failedCondition !== undefined && (
          <Alert color="warning" icon={<Icon name="warning" />}>
            {getFailedConditionMessage(failedCondition, failureWhen)}
          </Alert>
        )}
      </HttpActionTestJsonSection>
    </>
  );
}

type HttpActionTestJsonSectionProps = {
  label: string;
  description: string;
  content: unknown;
  children?: ReactNode;
};

function HttpActionTestJsonSection({
  label,
  description,
  content,
  children,
}: HttpActionTestJsonSectionProps) {
  return (
    <TitleSection
      withCard={false}
      asRegion
      label={label}
      description={description}
    >
      {children}
      <HttpActionTestCode>
        {JSON.stringify(content, null, 2)}
      </HttpActionTestCode>
    </TitleSection>
  );
}

type HttpActionTestHeadersProps = {
  headers: Record<string, unknown>;
};

function HttpActionTestHeaders({ headers }: HttpActionTestHeadersProps) {
  const entries = Object.entries(headers);

  return (
    <Stack gap="xs">
      <Text fw="bold">{t`Headers`}</Text>
      {entries.length > 0 ? (
        <Stack component="dl" gap="xs" m={0}>
          {entries.map(([name, value]) => (
            <Group key={name} gap="md" wrap="nowrap" align="flex-start">
              <Text component="dt" w="16rem" c="text-secondary">
                {name}
              </Text>
              <Text component="dd" m={0} flex={1} miw={0}>
                {typeof value === "string" ? value : JSON.stringify(value)}
              </Text>
            </Group>
          ))}
        </Stack>
      ) : (
        <Text c="text-secondary">{t`No headers`}</Text>
      )}
    </Stack>
  );
}

type HttpActionTestBodyProps = {
  body: string | null;
};

// as it was sent or arrived: parsing it would rewrite numbers and lose big integers
function HttpActionTestBody({ body }: HttpActionTestBodyProps) {
  return (
    <Stack gap="xs">
      <Text fw="bold">{t`Body`}</Text>
      {body !== null && body !== "" ? (
        <HttpActionTestCode>{body}</HttpActionTestCode>
      ) : (
        <Text c="text-secondary">{t`No body`}</Text>
      )}
    </Stack>
  );
}

function HttpActionTestCode({ children }: { children: string }) {
  return (
    <Code block mah={BODY_MAX_HEIGHT} data-testid="http-action-test-body">
      {children}
    </Code>
  );
}
