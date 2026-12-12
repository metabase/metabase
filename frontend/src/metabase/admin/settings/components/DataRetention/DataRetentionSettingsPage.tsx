import { match } from "ts-pattern";
import { t } from "ttag";

import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { useSearchParams } from "metabase/router";
import { SettingsPageWrapper } from "metabase/settings-components";
import { Box } from "metabase/ui";

import { DataRetentionForm } from "./DataRetentionForm";
import { useMockDataRetention } from "./mocks";

// PROTOTYPE: mocked
const MOCK_PARAM = "mock";
const MOCK_ERROR_VALUE = "error";

export function DataRetentionSettingsPage() {
  const [searchParams] = useSearchParams();
  const { state, saveSettings, runCleanup } = useMockDataRetention({
    shouldFail: searchParams.get(MOCK_PARAM) === MOCK_ERROR_VALUE,
  });

  return (
    <SettingsPageWrapper
      title={t`Data retention`}
      description={t`Choose how long to keep query history and audit logs, and when to delete what's older.`}
    >
      {match(state)
        .with({ status: "loaded" }, ({ data }) => (
          <DataRetentionForm
            dataRetention={data}
            onSave={saveSettings}
            onRunCleanup={runCleanup}
          />
        ))
        .with({ status: "loading" }, () => (
          <Box p="xxl" mih="20rem">
            <DelayedLoadingAndErrorWrapper loading error={null} />
          </Box>
        ))
        .with({ status: "error" }, ({ error }) => (
          <Box p="xxl" mih="20rem">
            <DelayedLoadingAndErrorWrapper loading={false} error={error} />
          </Box>
        ))
        .exhaustive()}
    </SettingsPageWrapper>
  );
}
