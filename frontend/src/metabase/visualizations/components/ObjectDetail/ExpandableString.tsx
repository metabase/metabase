import cx from "classnames";
import { type MouseEvent, useState } from "react";
import { t } from "ttag";

import CS from "metabase/css/core/index.css";
import { UnstyledButton } from "metabase/ui";

interface ExpandableStringProps {
  str?: string;
  length?: number;
}

export function ExpandableString({ str, length = 140 }: ExpandableStringProps) {
  const [expanded, setExpanded] = useState(false);

  if (!str) {
    return null;
  }

  const truncated = truncate(str, length);

  const toggleExpansion = (event: MouseEvent) => {
    event.stopPropagation();
    setExpanded((prev) => !prev);
  };

  if (truncated === str) {
    return <span>{str}</span>;
  }

  return (
    <span>
      {expanded ? str : truncated}{" "}
      <UnstyledButton
        type="button"
        className={cx(CS.block, CS.mt1, CS.link)}
        aria-expanded={expanded}
        onClick={toggleExpansion}
      >
        {expanded ? t`View less` : t`View more`}
      </UnstyledButton>
    </span>
  );
}

// inlined from humanize-plus
function truncate(str: string, length = 100, ending = "...") {
  if (str.length > length) {
    return str.substring(0, length - ending.length) + ending;
  }
  return str;
}
