import type { Dispatch, SetStateAction } from "react";
import { t } from "ttag";

import { DataTestSection } from "metabase/common/data-studio/components/DataTestSection";
import { Button, Group, Icon, Stack, Text } from "metabase/ui";
import { useTestActionMutation } from "metabase-enterprise/api";
import type {
  HttpActionFailureCondition,
  HttpActionParameter,
  WritebackActionId,
} from "metabase-types/api";

import { HttpActionTestInput } from "./HttpActionTestInput";
import { HttpActionTestOutcomeView } from "./HttpActionTestOutcomeView";
import type { HttpActionTestRunOutcome, HttpActionTestState } from "./types";
import {
  getTestRequestParameters,
  getTestValue,
  isNotNumberText,
} from "./utils";

type HttpActionTestPanelProps = {
  /** The saved action that the test runs. */
  actionId: WritebackActionId;
  /** The typed parameters of the action; the hidden ones are left out of the form. */
  parameters: readonly HttpActionParameter[];
  /** The conditions that fail a success status of the action, defaults included. */
  failureWhen: readonly HttpActionFailureCondition[];
  /** Whether the action caches its result, which a test doesn't read. */
  isCaching: boolean;
  state: HttpActionTestState;
  onStateChange: Dispatch<SetStateAction<HttpActionTestState>>;
};

export function HttpActionTestPanel({
  actionId,
  parameters,
  failureWhen,
  isCaching,
  state,
  onStateChange,
}: HttpActionTestPanelProps) {
  const [testAction, { isLoading }] = useTestActionMutation();
  const formParameters = parameters.filter(({ hidden }) => hidden !== true);
  const hasNotNumberValue = formParameters.some((parameter) =>
    isNotNumberText(parameter, getTestValue(parameter, state.values)),
  );

  const handleSend = async () => {
    try {
      const run = await testAction({
        action_id: actionId,
        parameters: getTestRequestParameters(formParameters, state.values),
      }).unwrap();
      const outcome: HttpActionTestRunOutcome = {
        type: "run",
        run,
        failureWhen,
      };
      onStateChange((current) => ({ ...current, outcome, lastRun: outcome }));
    } catch (error) {
      onStateChange((current) => ({
        ...current,
        outcome: { type: "refused", error },
      }));
    }
  };

  return (
    <Stack gap="2.5rem" data-testid="http-action-test-panel">
      <DataTestSection
        label={t`Parameters`}
        description={t`The values to send to the saved action.`}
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
              disabled={hasNotNumberValue}
              onClick={handleSend}
            >
              {t`Send`}
            </Button>
            {hasNotNumberValue && (
              <Text c="text-secondary">{t`Enter a number in each number field.`}</Text>
            )}
          </Group>
          {isCaching && (
            <Text c="text-secondary">{t`A test always calls the service, even though the action caches its result.`}</Text>
          )}
        </Stack>
      </DataTestSection>
      {state.outcome !== undefined && (
        <HttpActionTestOutcomeView outcome={state.outcome} />
      )}
    </Stack>
  );
}
