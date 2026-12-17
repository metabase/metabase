import { ForwardRefLink } from "metabase/common/components/Link";
import { ActionIcon, Icon, Tooltip } from "metabase/ui";
import * as Urls from "metabase/urls";

import { getDataAppGuideTitle } from "../guide/title";

type DataAppGuideHeadingLinkProps = {
  className?: string;
  onClick: () => void;
};

export function DataAppGuideHeadingLink({
  className,
  onClick,
}: DataAppGuideHeadingLinkProps) {
  const label = getDataAppGuideTitle();

  return (
    <Tooltip label={label}>
      <ActionIcon
        className={className}
        component={ForwardRefLink}
        to={Urls.dataAppsGuide()}
        variant="subtle"
        aria-label={label}
        onClick={onClick}
      >
        <Icon name="book_open" />
      </ActionIcon>
    </Tooltip>
  );
}
