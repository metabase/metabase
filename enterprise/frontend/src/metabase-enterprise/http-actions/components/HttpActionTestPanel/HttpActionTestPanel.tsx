import type { Dispatch, SetStateAction } from "react";
import { t } from "ttag";
import _ from "underscore";

import { TitleSection } from "metabase/common/data-studio/components/TitleSection";
import { Alert, Button, Group, Icon, Stack, Text } from "metabase/ui";
import { useTestActionMutation } from "metabase-enterprise/api";
import type { HttpActionFailureCondition } from "metabase-types/api";

import { HttpActionTestInput } from "./HttpActionTestInput";
import { HttpActionTestOutcomeView } from "./HttpActionTestOutcomeView";
import type {
  HttpActionTestParameter,
  HttpActionTestRunOutcome,
  HttpActionTestState,
  HttpActionTestTarget,
} from "./types";
import {
  getStaleTestResponseMessage,
  getTestRequestParameters,
  getTestValue,
  getTestValueError,
} from "./utils";

type HttpActionTestPanelProps = {
  /** The typed parameters of the action; the hidden ones are left out of the form. */
  parameters: readonly HttpActionTestParameter[];
  /** Undefined while the action can't be tested. */
  target: HttpActionTestTarget | undefined;
  /** The conditions that fail a success status of the action as it is, defaults included. */
  failureWhen: readonly HttpActionFailureCondition[];
  /** Why the action can't be tested yet, shown next to Send. */
  blocker?: string;
  /** Whether the action as it is caches its result, which a test doesn't read. */
  isCaching: boolean;
  state: HttpActionTestState;
  onStateChange: Dispatch<SetStateAction<HttpActionTestState>>;
};

export function HttpActionTestPanel({
  parameters,
  target,
  failureWhen,
  blocker,
  isCaching,
  state,
  onStateChange,
}: HttpActionTestPanelProps) {
  const [testAction, { isLoading }] = useTestActionMutation();
  const formParameters = parameters.filter(({ hidden }) => hidden !== true);
  const hasNotNumberValue = formParameters.some(
    (parameter) =>
      getTestValueError(parameter, getTestValue(parameter, state.values)) !==
      undefined,
  );
  const sendBlocker =
    blocker ??
    (hasNotNumberValue ? t`Enter a number in each number field.` : undefined);
  const isOutcomeStale =
    state.outcome !== undefined && !_.isEqual(state.outcome.target, target);

  const handleSend = async () => {
    if (target === undefined) {
      return;
    }
    try {
      const run = await testAction({
        ...target,
        parameters: getTestRequestParameters(formParameters, state.values),
      }).unwrap();
      const outcome: HttpActionTestRunOutcome = {
        type: "run",
        target,
        run,
        failureWhen,
      };
      onStateChange((current) => ({ ...current, outcome, lastRun: outcome }));
    } catch (error) {
      onStateChange((current) => ({
        ...current,
        outcome: { type: "refused", target, error },
      }));
    }
  };

  return (
    <Stack gap="2.5rem" data-testid="http-action-test-panel">
      <TitleSection
        withCard={false}
        asRegion
        label={t`Parameters`}
        description={t`The values to send. The test runs the action as it is here, unsaved changes included.`}
      >
        <Stack gap="md">
          {formParameters.length > 0 ? (
            formParameters.map((parameter) => (
              <HttpActionTestInput
                key={parameter.slug}
                parameter={parameter}
                value={getTestValue(parameter, state.values)}
                onChange={(value) =>
                  onStateChange((current) => ({
                    ...current,
                    values: { ...current.values, [parameter.slug]: value },
                  }))
                }
              />
            ))
          ) : (
            <Text c="text-secondary">{t`The action has no parameters to set.`}</Text>
          )}
          <Group gap="md">
            <Button
              variant="filled"
              leftSection={<Icon name="play" />}
              loading={isLoading}
              disabled={sendBlocker !== undefined || target === undefined}
              onClick={handleSend}
            >
              {t`Send`}
            </Button>
            {sendBlocker !== undefined && (
              <Text c="text-secondary">{sendBlocker}</Text>
            )}
          </Group>
          {isCaching && (
            <Text c="text-secondary">{t`A test always calls the service, even though the action caches its result.`}</Text>
          )}
        </Stack>
      </TitleSection>
      {isOutcomeStale && (
        <Alert color="warning" icon={<Icon name="warning" />}>
          {getStaleTestResponseMessage()}
        </Alert>
      )}
      {state.outcome !== undefined && (
        <HttpActionTestOutcomeView outcome={state.outcome} />
      )}
    </Stack>
  );
}
