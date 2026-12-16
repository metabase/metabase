import { match } from "ts-pattern";
import { t } from "ttag";

import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { useRomansVersion } from "metabase/common/components/PrototypeBar/use-romans-version";
import { PrototypePageHeader } from "metabase/common/components/PrototypePageHeader";
import { useSearchParams } from "metabase/router";
import { SettingsPageWrapper } from "metabase/settings-components";
import { Box, Flex, ScrollArea, Stack, Text } from "metabase/ui";

import { DataRetentionForm } from "./DataRetentionForm";
import { useMockDataRetention } from "./mocks";

// PROTOTYPE: mocked
const MOCK_PARAM = "mock";
const MOCK_ERROR_VALUE = "error";

// PROTOTYPE: Roman's version lays the page out itself. These match AdminSettingsLayout.
const CONTENT_MAX_WIDTH = "50rem";
const PAGE_PADDING = "2rem";
const PAGE_BOTTOM_PADDING = "4rem";

export function DataRetentionSettingsPage() {
  const [searchParams] = useSearchParams();
  const { state, saveSettings, runCleanup } = useMockDataRetention({
    shouldFail: searchParams.get(MOCK_PARAM) === MOCK_ERROR_VALUE,
  });
  const [isRomansVersion] = useRomansVersion();
  const title = t`Data retention`;
  const description = t`Choose how long to keep query history and audit logs, and when to delete what's older.`;

  const content = match(state)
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
    .exhaustive();

  if (isRomansVersion) {
    return (
      // Fills the scrolling column of the admin layout, which is this box's containing
      // block, so that column no longer scrolls and the title stays put.
      <Flex direction="column" pos="absolute" inset={0}>
        <Box px={PAGE_PADDING} pt={PAGE_PADDING} pb="sm">
          <PrototypePageHeader
            maw={CONTENT_MAX_WIDTH}
            mx="auto"
            title={title}
          />
        </Box>
        <ScrollArea flex={1} mih={0}>
          <Box px={PAGE_PADDING} pb={PAGE_BOTTOM_PADDING}>
            <Stack gap="xl" maw={CONTENT_MAX_WIDTH} mx="auto">
              <Text c="text-secondary" lh={1.5} maw="40rem">
                {description}
              </Text>
              {content}
            </Stack>
          </Box>
        </ScrollArea>
      </Flex>
    );
  }

  return (
    <SettingsPageWrapper title={title} description={description}>
      {content}
    </SettingsPageWrapper>
  );
}
