import cx from "classnames";
import { Fragment, useState } from "react";
import { t } from "ttag";

import { CollectionBadge } from "metabase/common/collections/components/CollectionBadge";
import {
  BREADCRUMB_TRAIL_CLASS_NAME,
  Breadcrumb,
} from "metabase/common/components/Breadcrumb";
import { ActionIcon, Box, Flex, Icon } from "metabase/ui";

import type { BreadcrumbCrumb } from "./types";

type CollectionBreadcrumbTrailProps = {
  path: BreadcrumbCrumb[];
  terminal?: BreadcrumbCrumb;
  truncateLongestFirst?: boolean;
};

export function CollectionBreadcrumbTrail({
  path,
  terminal,
  truncateLongestFirst = false,
}: CollectionBreadcrumbTrailProps) {
  const [isExpanded, setIsExpanded] = useState(false);
  const isCollapsed = path.length > 2 && !isExpanded;
  const pathItems: TrailItem[] = isCollapsed
    ? [...path.slice(0, 1), { kind: "expand" }, ...path.slice(-1)]
    : path;
  const items = terminal ? [...pathItems, terminal] : pathItems;

  return (
    <Flex
      align="center"
      className={cx(truncateLongestFirst && BREADCRUMB_TRAIL_CLASS_NAME)}
      miw="0"
    >
      {items.map((item, index) => (
        <Fragment key={getCrumbKey(item)}>
          {index > 0 && <BreadcrumbSeparator />}
          {item.kind === "expand" ? (
            <ActionIcon
              variant="subtle"
              aria-label={t`Expand`}
              onClick={() => setIsExpanded(true)}
            >
              <Icon name="ellipsis" />
            </ActionIcon>
          ) : (
            <CrumbContent crumb={item} showTooltip={truncateLongestFirst} />
          )}
        </Fragment>
      ))}
    </Flex>
  );
}

function BreadcrumbSeparator() {
  return (
    <Box
      c="text-secondary"
      fz="0.8em"
      fw="bold"
      mx="0.5rem"
      style={{ userSelect: "none" }}
    >
      /
    </Box>
  );
}

type CrumbContentProps = {
  crumb: BreadcrumbCrumb;
  showTooltip: boolean;
};

function CrumbContent({ crumb, showTooltip }: CrumbContentProps) {
  if (crumb.kind === "collection") {
    return (
      <CollectionBadge
        collectionId={crumb.collection.id}
        showTooltip={showTooltip}
        onClick={crumb.onClick}
      />
    );
  }

  return (
    <Breadcrumb
      icon={crumb.icon}
      to={crumb.to}
      showTooltip={showTooltip}
      onClick={crumb.onClick}
    >
      {crumb.label}
    </Breadcrumb>
  );
}

type BreadcrumbTrailItem = BreadcrumbCrumb;

type ExpandTrailItem = {
  kind: "expand";
};

type TrailItem = BreadcrumbTrailItem | ExpandTrailItem;

function getCrumbKey(crumb: TrailItem) {
  switch (crumb.kind) {
    case "collection":
      return `collection-${crumb.collection.id}`;
    case "static":
      return `static-${crumb.key}`;
    case "expand":
      return "expand";
  }
}
