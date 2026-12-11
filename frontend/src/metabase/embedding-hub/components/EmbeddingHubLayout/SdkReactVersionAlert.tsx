import { t } from "ttag";

import { useListSdkOutdatedReactHostsQuery } from "metabase/api/embedding-sdk";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import {
  SdkReactVersionWarningBody,
  useSdkReactVersionDocsUrl,
} from "metabase/embedding/settings/SdkReactVersionWarning";
import { Alert, Icon, Stack } from "metabase/ui";

export function SdkReactVersionAlert() {
  const { data: hosts = [] } = useListSdkOutdatedReactHostsQuery();
  const { url: docsUrl, showMetabaseLinks } = useSdkReactVersionDocsUrl();

  if (hosts.length === 0) {
    return null;
  }

  return (
    <Alert
      icon={<Icon name="warning" />}
      color="warning"
      title={t`Update host apps to React 19.2 or later`}
      mb="xl"
    >
      <Stack gap="md" align="flex-start">
        <SdkReactVersionWarningBody hosts={hosts} />
        {showMetabaseLinks && (
          <ExternalLink href={docsUrl}>{t`Learn more`}</ExternalLink>
        )}
      </Stack>
    </Alert>
  );
}
