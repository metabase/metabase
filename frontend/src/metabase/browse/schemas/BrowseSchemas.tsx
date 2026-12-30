import cx from "classnames";
import { t } from "ttag";

import {
  skipToken,
  useGetDatabaseQuery,
  useListDatabaseSchemasQuery,
  useListDatabasesQuery,
} from "metabase/api";
import { TableBrowser } from "metabase/browse/tables/TableBrowser";
import { BrowseCard } from "metabase/common/components/BrowseCard";
import { BrowseGrid } from "metabase/common/components/BrowseGrid";
import { BrowserCrumbs } from "metabase/common/components/BrowserCrumbs";
import { NotFound } from "metabase/common/components/ErrorPages";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import {
  MeasuredSkeleton,
  SkeletonSwap,
} from "metabase/common/components/Skeletons";
import { findDatabaseByName } from "metabase/common/utils/database";
import CS from "metabase/css/core/index.css";
import { useParams } from "metabase/router";
import { Flex } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { DatabaseId } from "metabase-types/api";

import S from "../components/BrowseContainer.module.css";
import { BrowseDataHeader } from "../components/BrowseDataHeader";
import { BrowsePageSkeleton } from "../components/BrowseSkeletons";
import { DatabaseQuickLinksMenu } from "../components/DatabaseQuickLinksMenu";

type Schema = { id: string; name: string };

// Typical names, so the skeleton has realistic line lengths
const SAMPLE_DATABASE_NAME = "Production warehouse";
const SAMPLE_SCHEMAS: Schema[] = [
  "public",
  "analytics",
  "staging",
  "marketing",
  "finance",
  "product_events",
].map((name) => ({ id: name, name }));

type SchemaListProps = {
  schemas: Schema[];
  databaseName: string;
  dbId: DatabaseId;
  slug: string;
};

const SchemaList = ({ schemas, databaseName, dbId, slug }: SchemaListProps) => (
  <>
    <Flex align="center" justify="space-between" pt="lg" pr="sm" pb="sm">
      <BrowserCrumbs
        crumbs={[
          { title: t`Databases`, to: "/browse/databases" },
          { title: databaseName },
        ]}
      />
      <DatabaseQuickLinksMenu databaseId={dbId} />
    </Flex>
    {schemas.length === 0 ? (
      <h2
        className={cx(CS.full, CS.textCentered, CS.textMedium)}
      >{t`This database doesn't have any tables.`}</h2>
    ) : (
      <BrowseGrid pt="xl">
        {schemas.map((schema) => (
          <BrowseCard
            key={schema.id}
            title={schema.name}
            icon="folder"
            to={Urls.browseSchemaBySlug(slug, schema.name)}
          />
        ))}
      </BrowseGrid>
    )}
  </>
);

type BrowseSchemasContainerProps = {
  /** Not there until loaded. */
  schemas: Schema[] | undefined;
  dbId: DatabaseId;
  params: { slug: string };
};

const BrowseSchemasContainer = ({
  schemas,
  dbId,
  params,
}: BrowseSchemasContainerProps) => {
  const singleSchema = schemas?.length === 1 ? schemas[0] : undefined;
  const { data: database } = useGetDatabaseQuery(
    singleSchema ? skipToken : { id: dbId },
  );

  return (
    <Flex
      className={S.browseContainer}
      flex={1}
      direction="column"
      wrap="nowrap"
      pt="lg"
      data-testid="browse-schemas"
    >
      <BrowseDataHeader />
      <Flex className={S.browseMain} direction="column" wrap="nowrap" flex={1}>
        <Flex maw="64rem" mx="auto" w="100%" direction="column">
          <SkeletonSwap
            loading={schemas == null}
            skeleton={
              <MeasuredSkeleton>
                <SchemaList
                  schemas={SAMPLE_SCHEMAS}
                  databaseName={SAMPLE_DATABASE_NAME}
                  dbId={dbId}
                  slug={params.slug}
                />
              </MeasuredSkeleton>
            }
          >
            {singleSchema && (
              <TableBrowser
                params={params}
                dbId={dbId}
                schemaName={singleSchema.name}
                // hide the schema since there's only one
                showSchemaInHeader={false}
              />
            )}
            {schemas && !singleSchema && (
              <SchemaList
                schemas={schemas}
                databaseName={database?.name ?? ""}
                dbId={dbId}
                slug={params.slug}
              />
            )}
          </SkeletonSwap>
        </Flex>
      </Flex>
    </Flex>
  );
};

const BrowseSchemasByDatabaseName = ({
  databaseName,
  params,
}: {
  databaseName: string;
  params: { slug: string };
}) => {
  const { data, isLoading, error } = useListDatabasesQuery();
  const database = findDatabaseByName(data?.data ?? [], databaseName);

  if (error) {
    return <LoadingAndErrorWrapper error={error} />;
  }

  if (isLoading) {
    return <BrowsePageSkeleton cards={SAMPLE_SCHEMAS.length} withCrumbs />;
  }

  if (!database) {
    return <NotFound />;
  }

  return <BrowseSchemasForDatabase dbId={database.id} params={params} />;
};

export const BrowseSchemas = () => {
  const { slug = "" } = useParams<{ slug: string }>();
  const params = { slug };
  const dbId = Urls.extractEntityId(slug);

  if (dbId == null) {
    return <BrowseSchemasByDatabaseName databaseName={slug} params={params} />;
  }

  return <BrowseSchemasForDatabase dbId={dbId} params={params} />;
};

const BrowseSchemasForDatabase = ({
  dbId,
  params,
}: {
  dbId: number;
  params: { slug: string };
}) => {
  const { data, isLoading, error } = useListDatabaseSchemasQuery({ id: dbId });

  if (error) {
    return <LoadingAndErrorWrapper error={error} />;
  }

  const schemas: Schema[] | undefined = isLoading
    ? undefined
    : (data ?? []).map((name) => ({ id: name, name }));

  return (
    <BrowseSchemasContainer schemas={schemas} dbId={dbId} params={params} />
  );
};
