/* eslint-disable @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import cx from "classnames";
import { useMemo } from "react";
import { t } from "ttag";

import NoResults from "assets/img/no_results.svg";
import { useListDatabasesQuery } from "metabase/api";
import { BrowseCard } from "metabase/common/components/BrowseCard";
import { BrowseGrid } from "metabase/common/components/BrowseGrid";
import { EmptyState } from "metabase/common/components/EmptyState";
import { Link } from "metabase/common/components/Link";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import {
  MeasuredSkeleton,
  SkeletonSwap,
} from "metabase/common/components/Skeletons";
import CS from "metabase/css/core/index.css";
import { getUserIsAdmin } from "metabase/current-user";
import { getEngineLogo } from "metabase/databases/utils/engine";
import { useSelector } from "metabase/redux";
import { Box, Flex, Group, Stack, Text, Title } from "metabase/ui";
import * as Urls from "metabase/urls";
import { newDatabase } from "metabase/urls";
import type { DatabaseId } from "metabase-types/api";

import S from "../components/BrowseContainer.module.css";
import { BrowseDataHeader } from "../components/BrowseDataHeader";
import { DatabaseQuickLinksMenu } from "../components/DatabaseQuickLinksMenu";

import DB from "./BrowseDatabases.module.css";
import { trackAddDatabaseDBList } from "./analytics";

type DatabaseCard = {
  id: DatabaseId;
  name: string;
  url: string;
};

// Typical names, so the skeleton has realistic line lengths
const SAMPLE_DATABASE_CARDS: DatabaseCard[] = [
  "Production warehouse",
  "Product analytics",
  "Marketing data",
].map((name, index) => ({ id: -(index + 1), name, url: "" }));

export const BrowseDatabases = () => {
  const isAdmin = useSelector(getUserIsAdmin);

  const { data, error } = useListDatabasesQuery();
  const databases = data?.data;

  const databaseCards = useMemo(
    () =>
      databases?.map((database) => {
        const hasNameCollision = databases.some(
          (db) => db.id !== database.id && db.name === database.name,
        );

        return {
          id: database.id,
          name: database.name,
          // in case of name collisions, use id-slug url for uniqueness
          url: hasNameCollision
            ? Urls.browseDatabase(database)
            : Urls.permalinkDatabase(database),
        };
      }),
    [databases],
  );

  if (error) {
    return <LoadingAndErrorWrapper error />;
  }

  if (databaseCards?.length === 0 && !isAdmin) {
    return (
      <EmptyState
        className={S.centeredEmptyState}
        title={<Box mb="sm">{t`No databases here yet`}</Box>}
        illustrationElement={
          <Box mb="sm">
            <img src={NoResults} />
          </Box>
        }
      />
    );
  }

  return (
    <Flex
      className={S.browseContainer}
      flex={1}
      direction="column"
      wrap="nowrap"
      pt="lg"
    >
      <BrowseDataHeader />
      <Flex className={S.browseMain} direction="column" wrap="nowrap" flex={1}>
        <Flex maw="64rem" mx="auto" w="100%" direction="column">
          <SkeletonSwap
            loading={databaseCards == null}
            skeleton={
              <MeasuredSkeleton>
                <BrowseGrid>
                  <DatabaseCards
                    databaseCards={SAMPLE_DATABASE_CARDS}
                    isAdmin={isAdmin}
                  />
                </BrowseGrid>
              </MeasuredSkeleton>
            }
          >
            {databaseCards && (
              <BrowseGrid data-testid="database-browser">
                <DatabaseCards
                  databaseCards={databaseCards}
                  isAdmin={isAdmin}
                />
              </BrowseGrid>
            )}
          </SkeletonSwap>
        </Flex>
      </Flex>
    </Flex>
  );
};

type DatabaseCardsProps = {
  databaseCards: DatabaseCard[];
  isAdmin: boolean;
};

const DatabaseCards = ({ databaseCards, isAdmin }: DatabaseCardsProps) => (
  <>
    {databaseCards.map((databaseCard) => (
      <BrowseCard
        to={databaseCard.url}
        key={databaseCard.id}
        title={databaseCard.name}
        icon="database"
        size="lg"
        className={DB.databaseCard}
      >
        <DatabaseQuickLinksMenu
          databaseId={databaseCard.id}
          className={DB.quickLinksTrigger}
        />
      </BrowseCard>
    ))}
    {isAdmin && <AddDatabaseCard />}
  </>
);

const CardImageWrapper = ({ database }: { database: string }) => {
  return (
    <Box
      bg="core-white"
      h="xxl"
      w="xxl"
      className={CS.rounded}
      style={{
        boxShadow:
          // eslint-disable-next-line metabase/no-color-literals
          "0px 0px 0px 1px rgba(0, 0, 0, 0.05), 0px 1px 4px 0px rgba(0, 0, 0, 0.10)",
      }}
    >
      <Box
        component="img"
        src={getEngineLogo(database)}
        alt={t`${database} database logo`}
        h="xxl"
        w="xxl"
        p="xxs"
      />
    </Box>
  );
};

const AddDatabaseCard = () => (
  <Link to={newDatabase()} onClick={() => trackAddDatabaseDBList()}>
    <Stack
      h="8.5rem"
      justify="space-between"
      p="xl"
      className={cx(CS.rounded, CS.bordered, DB.addCard)}
    >
      <Group gap="xxs">
        <CardImageWrapper database={"postgres"} />
        <CardImageWrapper database={"mysql"} />
        <CardImageWrapper database={"snowflake"} />
      </Group>
      <div>
        <Title order={2} size="md" lh={1.2} c="inherit">
          {t`Add a database`}
        </Title>
        <Text
          c="inherit"
          fz="sm"
          lh={1}
          span
        >{t`20+ data connectors. Start exploring in minutes.`}</Text>
      </div>
    </Stack>
  </Link>
);
