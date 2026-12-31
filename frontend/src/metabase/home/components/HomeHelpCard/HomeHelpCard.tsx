import cx from "classnames";
import type { JSX } from "react";
import { t } from "ttag";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { useUniqueId } from "metabase/common/hooks/use-unique-id";
import CS from "metabase/css/core/index.css";
import { useSelector } from "metabase/redux";
import { getDocsUrl } from "metabase/selectors/settings";
import {
  getApplicationName,
  getShowMetabaseLinks,
} from "metabase/selectors/whitelabel";
import { Card, Flex, Icon, Text } from "metabase/ui";

export const HomeHelpCard = (): JSX.Element | null => {
  const cardTitleId = useUniqueId();
  const applicationName = useSelector(getApplicationName);
  const showMetabaseLinks = useSelector(getShowMetabaseLinks);
  const docsUrl = useSelector((state) =>
    getDocsUrl(state, {
      page: "getting-started/start",
      latest: true,
      utm: { utm_campaign: "home", utm_content: "home_help_card" },
    }),
  );

  if (!showMetabaseLinks) {
    return null;
  }

  return (
    <Card
      component={ExternalLink}
      href={docsUrl}
      aria-labelledby={cardTitleId}
      withBorder
      shadow="none"
      py="lg"
      px="xl"
      classNames={{
        root: cx(
          CS.bgBrandHover,
          CS.hoverParent,
          CS.hoverDisplay,
          CS.textBrandHover,
        ),
      }}
    >
      <Flex align="center" h="100%" gap="lg">
        <Icon name="reference" />
        <Text
          id={cardTitleId}
          fw="bold"
          fz="md"
          style={{
            color: "inherit",
          }}
        >{t`${applicationName} tips`}</Text>
      </Flex>
    </Card>
  );
};
