import { BrowseGrid } from "metabase/common/components/BrowseGrid";
import { LoadingSkeleton } from "metabase/common/components/Skeletons";
import { Card, Flex, Skeleton } from "metabase/ui";

import S from "./BrowseContainer.module.css";
import { BrowseDataHeader } from "./BrowseDataHeader";

const CARD_TITLE_WIDTHS = ["55%", "40%", "65%", "45%", "60%", "50%"];

type BrowsePageSkeletonProps = {
  cards: number;
  /** Adds the breadcrumbs row that sits above schema and table grids. */
  withCrumbs?: boolean;
};

/**
 * A whole browse page, with its real header, for when the database it's about
 * isn't known yet, so the page itself can't be rendered from sample data.
 */
export const BrowsePageSkeleton = ({
  cards,
  withCrumbs = false,
}: BrowsePageSkeletonProps) => (
  <Flex
    className={S.browseContainer}
    flex={1}
    direction="column"
    wrap="nowrap"
    pt="lg"
  >
    <BrowseDataHeader />
    <Flex className={S.browseMain} direction="column" wrap="nowrap" flex={1}>
      <LoadingSkeleton maw="64rem" mx="auto" w="100%" gap={0}>
        {withCrumbs && (
          <Flex align="center" mih={32} mt="lg" mb="sm">
            <Skeleton h={12} w={200} radius="xs" />
          </Flex>
        )}
        <BrowseGrid pt={withCrumbs ? "xl" : undefined}>
          {Array.from({ length: cards }, (_, index) => (
            <Card key={index} withBorder shadow="none" h="4rem" p="1.5rem">
              <Flex align="center" gap="sm" h="100%">
                <Skeleton h={16} w={16} radius="xs" flex="none" />
                <Skeleton
                  h={14}
                  w={CARD_TITLE_WIDTHS[index % CARD_TITLE_WIDTHS.length]}
                  radius="xs"
                />
              </Flex>
            </Card>
          ))}
        </BrowseGrid>
      </LoadingSkeleton>
    </Flex>
  </Flex>
);
