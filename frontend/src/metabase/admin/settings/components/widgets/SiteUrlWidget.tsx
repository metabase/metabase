import { useState } from "react";
import { jt, t } from "ttag";

import { getErrorMessage } from "metabase/api/utils/errors";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { InputWithSelectPrefix } from "metabase/common/components/InputWithSelectPrefix";
import { useHasTokenFeature, useStoreUrl } from "metabase/common/hooks";
import { useAdminSetting } from "metabase/settings";
import {
  SetByEnvVarWrapper,
  SettingHeader,
} from "metabase/settings-components";
import { Box, Stack, Text } from "metabase/ui";

export function SiteUrlWidget() {
  const { value, updateSetting, description, isLoading, settingDetails } =
    useAdminSetting("site-url");
  const isHosted = useHasTokenFeature("hosting");
  const [errorMessage, setErrorMessage] = useState("");

  const handleChange = (newValue: string) => {
    if (newValue === value) {
      return;
    }
    updateSetting({ key: "site-url", value: newValue }).then((response) => {
      setErrorMessage("");
      if (response?.error) {
        setErrorMessage(
          getErrorMessage(response.error, t`Error saving Site URL`),
        );
      }
    });
  };

  if (isLoading) {
    return null;
  }

  if (isHosted) {
    return <HostedSiteUrl siteUrl={value} />;
  }

  return (
    <Box data-testid="site-url-setting">
      <SettingHeader
        id="site-url"
        title={t`Site url`}
        description={
          <>
            <strong>{t`Only change this if you know what you're doing!`}</strong>{" "}
            {description}
          </>
        }
      />
      <SetByEnvVarWrapper settingKey="site-url" settingDetails={settingDetails}>
        <InputWithSelectPrefix
          value={value || ""}
          onChange={(newValue: string) => handleChange(newValue)}
          prefixes={["https://", "http://"]}
          defaultPrefix="http://"
          placeholder={"http://example.com"}
        />
        {errorMessage && (
          <Text size="sm" c="feedback-negative" mt="sm">
            {errorMessage}
          </Text>
        )}
      </SetByEnvVarWrapper>
    </Box>
  );
}

/** On Metabase Cloud the address is managed by the Store, so show it read-only and point there. */
function HostedSiteUrl({ siteUrl }: { siteUrl: string | null | undefined }) {
  const storeUrl = useStoreUrl();

  return (
    <Box data-testid="site-url-setting">
      <SettingHeader id="site-url" title={t`Instance URL`} />
      <Stack gap="xs">
        {siteUrl && <Text fw="bold">{siteUrl}</Text>}
        <Text c="text-secondary">
          {jt`You can change the URL of your instance in the ${(
            <ExternalLink key="store-link" href={storeUrl}>
              {t`Metabase Store`}
            </ExternalLink>
          )}.`}
        </Text>
      </Stack>
    </Box>
  );
}
