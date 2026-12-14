import { t } from "ttag";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { Flex, Icon, Tooltip } from "metabase/ui";

import S from "./NavbarStoreLink.module.css";

export function NavbarStoreLink() {
  return (
    <Tooltip label={t`Explore paid features`}>
      <ExternalLink
        href="https://www.metabase.com/upgrade"
        data-testid="store-link"
        className={S.root}
      >
        <Flex align="center" justify="center" className={S.iconWrapper}>
          <Icon name="store" size={20} />
        </Flex>
      </ExternalLink>
    </Tooltip>
  );
}
