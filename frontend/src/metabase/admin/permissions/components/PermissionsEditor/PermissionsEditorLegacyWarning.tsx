import { t } from "ttag";

import { useToggle } from "metabase/common/hooks/use-toggle";
import { useUrlWithUtm } from "metabase/common/hooks/use-url-with-utm";
import { Alert, Anchor, Box, Icon, Text } from "metabase/ui";

const DOCS_URL =
  "https://www.metabase.com/docs/v0.50/permissions/no-self-service-deprecation";

export const PermissionsEditorLegacyNoSelfServiceWarning = () => {
  const [isExpanded, { toggle }] = useToggle(false);
  const docsUrl = useUrlWithUtm(DOCS_URL, {
    utm_medium: "docs",
    utm_campaign: "permissions",
    utm_content: "legacy_permissions_warning",
  });

  return (
    <Box mt="lg" mb="sm" style={{ marginInlineEnd: "2.5rem" }}>
      <Alert size="compact" variant="light" icon={<Icon name="warning" />}>
        <Text fw="bold" c="text-secondary">
          {t`The “No self-service” access level for View data is going away.`}
          {!isExpanded && (
            <>
              {" "}
              <Text
                fw="bold"
                c="core-brand"
                onClick={toggle}
                component="span"
                style={{ cursor: "pointer" }}
              >{t`Read more`}</Text>
            </>
          )}
        </Text>

        {isExpanded && (
          <Text>
            {t`In a future release, if a group’s View data access for a database (or any of its schemas or tables) is still set to “No self-service (deprecated)”, Metabase will automatically change that group’s View data access for the entire database to “Blocked”. We’ll be defaulting to “Blocked”, the least permissive View data access, to prevent any unintended access to data.`}{" "}
            <Anchor
              fw="bold"
              target="_blank"
              href={docsUrl}
            >{t`Need help? See our docs.`}</Anchor>
          </Text>
        )}
      </Alert>
    </Box>
  );
};
