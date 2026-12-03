import { useEffect, useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { UpsellSemanticSearchPill } from "metabase/admin/upsells/UpsellSemanticSearch";
import { getErrorMessage } from "metabase/api/utils";
import type { SearchSettingsWidgetProps } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import {
  getPlan,
  getSetting,
  isProPlan,
  useAdminSetting,
} from "metabase/settings";
import {
  BasicAdminSettingInput,
  SettingHeader,
} from "metabase/settings-components";
import { Box, Progress, Stack, Text, Tooltip } from "metabase/ui";
import { useGetSemanticSearchStatusQuery } from "metabase-enterprise/api/search";

function useLatch(bool: boolean) {
  const [hasSeenTrue, setHasSeenTrue] = useState(bool);

  useEffect(() => {
    if (bool && !hasSeenTrue) {
      setHasSeenTrue(true);
    }
  }, [hasSeenTrue, bool]);

  return hasSeenTrue;
}

export function SearchSettingsWidget({
  statusPollingInterval = 5000,
}: SearchSettingsWidgetProps) {
  const plan = useSelector((state) =>
    getPlan(getSetting(state, "token-features")),
  );
  const shouldUpsell = !isProPlan(plan);

  const { value } = useAdminSetting("search-engine");
  const semanticSearchEnabled = value === "semantic";

  return (
    <Stack data-testid="search-engine-setting">
      <Stack gap="0">
        <SettingHeader
          id="search-engine"
          title={t`Advanced semantic search`}
          description={t`Provides more relevant search results.`}
        />

        {shouldUpsell && (
          <div>
            <UpsellSemanticSearchPill source="settings-general" />
          </div>
        )}
      </Stack>

      {!shouldUpsell && (
        <>
          <Box>
            <Tooltip label={t`Contact support to change this setting.`}>
              <Box display="inline-flex">
                <BasicAdminSettingInput
                  name="search-engine"
                  inputType="boolean"
                  value={semanticSearchEnabled}
                  disabled
                  onChange={_.noop}
                />
              </Box>
            </Tooltip>
          </Box>

          {semanticSearchEnabled && (
            <SearchIndexStatus pollingInterval={statusPollingInterval} />
          )}
        </>
      )}
    </Stack>
  );
}

function SearchIndexStatus({ pollingInterval }: { pollingInterval: number }) {
  const [hasFinishedIndexing, setHasFinishedIndexing] = useState(false);
  const response = useGetSemanticSearchStatusQuery(undefined, {
    pollingInterval: hasFinishedIndexing ? 0 : pollingInterval,
    refetchOnMountOrArgChange: true,
  });
  const { indexed_count = 0, total_est = 1 } = response.data ?? {};

  // The total is an estimate, so treat 95 percent as complete.
  const estimatedPercentComplete = Math.round(
    (indexed_count / total_est) * 100,
  );
  const progress =
    estimatedPercentComplete >= 95 ? 100 : estimatedPercentComplete;
  const isIndexing = useLatch(response.data !== undefined && progress !== 100);

  useEffect(() => {
    if (!response.isFetching && progress === 100) {
      setHasFinishedIndexing(true);
    }
  }, [response.isFetching, progress]);

  if (response.error) {
    return (
      <Text c="feedback-negative">
        {getErrorMessage(
          response,
          t`Unable to fetch health status of search index.`,
        )}
      </Text>
    );
  }
  if (!isIndexing) {
    return null;
  }
  return (
    <Stack gap="xxs">
      <Progress
        size="md"
        value={progress}
        maw="25rem"
        animated={progress < 100}
      />
      <Text c="text-secondary" size="md">
        {progress === 100
          ? t`Initialized search index`
          : t`Initializing search index...`}
      </Text>
    </Stack>
  );
}
