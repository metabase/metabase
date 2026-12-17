import { t } from "ttag";

import { Box, Flex, Stack, Text, Title } from "metabase/ui";
import { DataAppTestRunActions } from "metabase-enterprise/data-apps/data-studio/components/DataAppTestRunActions";
import type { DataTestRunDetail, DataTestType } from "metabase-types/api";

import { getDataTestTypeDefinition } from "../../test-types";
import type { DataTestByType } from "../../types";
import { DataTestRunInfo } from "../DataTestRunInfo";
import { DataTestRunResultSection } from "../DataTestRunResultSection";

type DataTestRunProps<K extends DataTestType> = {
  testType: K;
  test: DataTestByType[K];
  run: DataTestRunDetail;
};

export function DataTestRun<K extends DataTestType>({
  testType,
  test,
  run,
}: DataTestRunProps<K>) {
  const definition = getDataTestTypeDefinition(testType);
  const { getTestUrl } = definition.useTestUrls();
  const { SubjectLink } = definition;

  return (
    <Flex gap="xl" align="start" wrap="wrap" data-testid="data-test-run">
      <Box flex="1 1 30rem" miw={0}>
        {run.can_read_result && run.result !== null ? (
          <DataTestRunResultSection
            result={run.result}
            testUrl={getTestUrl(test)}
          />
        ) : (
          <Stack component="section" aria-label={t`Result`} gap="lg">
            <Title order={4}>{t`Result`}</Title>
            <Text c="text-secondary">{getMissingResultMessage(run)}</Text>
          </Stack>
        )}
      </Box>
      <Stack flex="0 1 20rem" gap="lg">
        <SubjectLink test={test} />
        <DataTestRunInfo run={run} />
        <DataAppTestRunActions testType={testType} test={test} run={run} />
      </Stack>
    </Flex>
  );
}

function getMissingResultMessage(run: DataTestRunDetail) {
  if (run.status === "started") {
    return t`This run is still in progress.`;
  }
  if (!run.can_read_result) {
    return t`You don't have permission to see the result of this run.`;
  }
  return t`This run has no stored result.`;
}
