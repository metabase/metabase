import type { ReactNode } from "react";
import { t } from "ttag";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Alert, Code, Group, Icon, Stack, Text } from "metabase/ui";

import type { HttpActionTestOutcome } from "./types";
import { getFailedConditionMessage, getRefusedTestError } from "./utils";

export function HttpActionTestOutcomeView({
  outcome,
}: {
  outcome: HttpActionTestOutcome;
}) {
  if (outcome.type === "refused") {
    return (
      <OutcomeSection
        label={t`Error`}
        description={t`The test endpoint refused the test.`}
      >
        <BodyCode>{toJson(getRefusedTestError(outcome.error))}</BodyCode>
      </OutcomeSection>
    );
  }
  const { request, response, result, error } = outcome.run;
  const failedCondition = error?.["failure-condition"];
  return (
    <>
      <OutcomeSection
        label={t`Request`}
        description={t`As it was sent, with secrets masked.`}
      >
        <Code block>{`${request.method} ${request.url}`}</Code>
        <MessageParts headers={request.headers} body={request.body} />
      </OutcomeSection>
      <OutcomeSection
        label={t`Raw response`}
        description={t`As it arrived, with secrets masked. The app never sees it.`}
      >
        {response !== undefined ? (
          <>
            <Group gap="sm">
              <Text fw="bold">{t`Status`}</Text>
              <Text>{response.status}</Text>
            </Group>
            {response.truncated && (
              <WarningAlert>{t`The response is over 1 MB, so only its first 1 MB shows.`}</WarningAlert>
            )}
            <MessageParts headers={response.headers} body={response.body} />
          </>
        ) : (
          <Text c="text-secondary">{t`No response arrived.`}</Text>
        )}
      </OutcomeSection>
      <OutcomeSection
        label={t`What the app gets`}
        description={
          error !== undefined
            ? t`The request failed, and the app gets this error.`
            : t`The result fields of the response.`
        }
      >
        {failedCondition !== undefined && (
          <WarningAlert>
            {getFailedConditionMessage(failedCondition, outcome.failureWhen)}
          </WarningAlert>
        )}
        <BodyCode>{toJson(error ?? result ?? {})}</BodyCode>
      </OutcomeSection>
    </>
  );
}

type PartProps = { label: string; children: ReactNode };

function OutcomeSection(props: PartProps & { description: string }) {
  return <TitleSection {...props} withCard={false} asRegion />;
}

function MessageParts({
  headers,
  body,
}: {
  headers: Record<string, unknown>;
  body: string | null;
}) {
  const entries = Object.entries(headers);
  return (
    <>
      <Part label={t`Headers`}>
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
      </Part>
      <Part label={t`Body`}>
        {/* as it was sent or arrived: parsing it would rewrite numbers and lose big integers */}
        {body !== null && body !== "" ? (
          <BodyCode>{body}</BodyCode>
        ) : (
          <Text c="text-secondary">{t`No body`}</Text>
        )}
      </Part>
    </>
  );
}

function Part({ label, children }: PartProps) {
  return (
    <Stack gap="xs">
      <Text fw="bold">{label}</Text>
      {children}
    </Stack>
  );
}

function WarningAlert({ children }: { children: ReactNode }) {
  return (
    <Alert color="warning" icon={<Icon name="warning" />}>
      {children}
    </Alert>
  );
}

function BodyCode({ children }: { children: string }) {
  return (
    <Code block mah="30rem" data-testid="http-action-test-body">
      {children}
    </Code>
  );
}

const toJson = (value: unknown) => JSON.stringify(value, null, 2);
