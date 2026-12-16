import { useMemo } from "react";

import { useMetadataToasts } from "metabase/common/hooks";
import { RunButton } from "metabase/transforms/components/RunButton";
import { Box, Tooltip } from "metabase/ui";
import type { DataTestType } from "metabase-types/api";

import {
  type DataTestRunTriggeredFrom,
  trackDataTestTriggerManualRun,
} from "../../analytics";
import { getDataTestTypeDefinition } from "../../test-types";
import type { DataTest } from "../../types";
import {
  getRunDataTestCacheKey,
  getRunErrorMessage,
  getRunStatusInfo,
  isMeteredDataTestType,
} from "../../utils";

type DataTestRunButtonProps = {
  readonly testType: DataTestType;
  readonly test: DataTest;
  readonly readOnly: boolean;
  readonly triggeredFrom: DataTestRunTriggeredFrom;
};

export function DataTestRunButton({
  testType,
  test,
  readOnly,
  triggeredFrom,
}: DataTestRunButtonProps) {
  const definition = getDataTestTypeDefinition(testType);
  const [runTest, { isLoading }] = definition.useRunTestMutation({
    fixedCacheKey: getRunDataTestCacheKey(testType, test.id),
  });
  const run = useMemo(() => getRunStatusInfo(test.last_run), [test.last_run]);
  const { sendErrorToast } = useMetadataToasts();

  const handleRun = async () => {
    trackDataTestTriggerManualRun({
      testType,
      testId: test.id,
      triggeredFrom,
    });
    const { error } = await runTest(test.id);
    if (error) {
      sendErrorToast(getRunErrorMessage(error));
    }
  };

  return (
    <Tooltip
      label={test.database_refusal?.message}
      disabled={test.database_refusal === null}
    >
      {/* the span keeps the tooltip working over the disabled button, which emits no pointer events */}
      <Box component="span" display="inline-flex">
        <RunButton
          id={test.id}
          run={run}
          isLoading={isLoading}
          isDisabled={readOnly}
          isMetered={isMeteredDataTestType(testType)}
          onRun={handleRun}
        />
      </Box>
    </Tooltip>
  );
}
