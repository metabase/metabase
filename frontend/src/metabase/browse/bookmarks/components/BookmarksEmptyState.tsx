import { t } from "ttag";

import { EmptyState } from "metabase/common/components/EmptyState";
import { ExternalLink } from "metabase/common/components/ExternalLink";
import { Link } from "metabase/common/components/Link";
import { useDocsUrl } from "metabase/common/hooks";
import { Button, Flex, Group, Icon, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";

export function BookmarksEmptyState() {
  const { url: bookmarksDocsUrl, showMetabaseLinks } = useDocsUrl(
    "exploration-and-organization/exploration",
    { anchor: "bookmarks" },
  );

  return (
    <Flex align="center" justify="center" mih="70vh">
      <Stack maw="30rem" gap="lg" align="center">
        <EmptyState
          illustrationElement={
            <Icon name="bookmark" size={40} c="text-secondary" />
          }
          title={t`Get back to the things you use most`}
          message={t`Bookmarks are your own shortcuts to questions, models, metrics, dashboards and collections. To add one, open an item and select the bookmark icon at the top of its page.`}
        />
        <Group gap="lg" justify="center">
          {showMetabaseLinks && (
            <Button
              component={ExternalLink}
              href={bookmarksDocsUrl}
              variant="subtle"
            >{t`Read the docs`}</Button>
          )}
          <Button
            component={Link}
            to={Urls.collection()}
            variant="filled"
          >{t`Browse collections`}</Button>
        </Group>
      </Stack>
    </Flex>
  );
}
