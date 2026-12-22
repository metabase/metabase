import { useMemo } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { ForwardRefLink } from "metabase/common/components/Link";
import { OverviewVisualization } from "metabase/common/data-studio/components/OverviewVisualization";
import {
  useMetadataProvider,
  useQuestionFromOptsBuilder,
} from "metabase/metadata-store";
import {
  DefaultFilterNote,
  RequiredFilterEmptyState,
  type TableQueryWithRequiredFilter,
  withRequiredFilterDefault,
} from "metabase/querying/required-filter";
import { Button, Flex, Group, Stack } from "metabase/ui";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import type { Table, TableId } from "metabase-types/api";

import { DescriptionSection } from "./DescriptionSection";
import S from "./TableOverview.module.css";

type TableOverviewProps = {
  table: Table;
};

export function TableOverview({ table }: TableOverviewProps) {
  const metadataProvider = useMetadataProvider(table.db_id);
  const buildQuestion = useQuestionFromOptsBuilder();
  const overviewQuery = useMemo(() => {
    const resolved = getOverviewQuery(table.id, metadataProvider);
    if (resolved?.type === "query") {
      return {
        ...resolved,
        card: buildQuestion({
          dataset_query: Lib.toJsQuery(resolved.query),
        }).card(),
      };
    }
    return resolved;
  }, [table.id, metadataProvider, buildQuestion]);

  return (
    <Flex flex={1} gap={0}>
      <Flex direction="column" flex={1} mah={700} gap="xs">
        {match(overviewQuery)
          .with({ type: "needs-value" }, ({ query, violation }) => (
            <Flex direction="column" className={S.emptyState}>
              <RequiredFilterEmptyState
                query={query}
                violation={violation}
                action={
                  <Group gap="sm" justify="center">
                    <Button
                      component={ForwardRefLink}
                      to={Urls.queryBuilderTable(table.id, table.db_id)}
                      variant="light"
                    >
                      {t`Open in query builder`}
                    </Button>
                    {table.can_write && (
                      <Button
                        component={ForwardRefLink}
                        to={Urls.dataStudioData({
                          databaseId: table.db_id,
                          schemaName: table.schema ?? "",
                          tableId: table.id,
                        })}
                        variant="default"
                      >
                        {t`Configure table metadata`}
                      </Button>
                    )}
                  </Group>
                }
              />
            </Flex>
          ))
          .with({ type: "query" }, ({ card, defaultFilterName }) => (
            <>
              <Flex direction="column" flex={1} mih={0}>
                <OverviewVisualization card={card} />
              </Flex>
              {defaultFilterName && (
                <DefaultFilterNote filterName={defaultFilterName} />
              )}
            </>
          ))
          .with(undefined, () => null)
          .exhaustive()}
      </Flex>
      <Stack flex="0 0 360px" className={S.descriptionSection} mah={700}>
        <DescriptionSection table={table} />
      </Stack>
    </Flex>
  );
}

function getOverviewQuery(
  tableId: TableId,
  metadataProvider: Lib.MetadataProvider,
): TableQueryWithRequiredFilter | undefined {
  const tableMetadata = Lib.tableOrCardMetadata(metadataProvider, tableId);
  if (tableMetadata == null) {
    return undefined;
  }

  const query = Lib.queryFromTableOrCardMetadata(
    metadataProvider,
    tableMetadata,
  );
  return withRequiredFilterDefault(query);
}
