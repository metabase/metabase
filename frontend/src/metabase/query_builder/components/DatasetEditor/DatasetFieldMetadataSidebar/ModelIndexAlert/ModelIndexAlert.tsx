import { jt, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { Alert, Icon, Stack, Text } from "metabase/ui";
import * as Urls from "metabase/urls";
import { isWithinIframe } from "metabase/utils/iframe";

import { trackModelIndexMigrationLinkClicked } from "../../../../analytics";

export function ModelIndexAlert() {
  const isAdmin = useSelector(getUserIsAdmin);
  const hasDataStudioLink = isAdmin && !isWithinIframe();
  const dataStudio = hasDataStudioLink ? (
    <Link
      key="data-studio"
      to={Urls.dataStudioData()}
      variant="brand"
      onClick={() =>
        trackModelIndexMigrationLinkClicked({
          triggeredFrom: "model_index_alert",
        })
      }
    >
      {t`Data Studio`}
    </Link>
  ) : (
    t`Data Studio`
  );

  return (
    <Alert
      size="compact"
      variant="light"
      icon={<Icon name="info" />}
      data-testid="model-index-alert"
    >
      <Stack gap="md" align="flex-start">
        {t`Searching the records of a model won't be supported in a future release. Search the records of a table instead: turn on "Surface records in search" for a text field of the table.`}
        <Text size="sm" c="text-secondary">
          {jt`An admin can turn it on in the table metadata in ${dataStudio}.`}
        </Text>
      </Stack>
    </Alert>
  );
}
