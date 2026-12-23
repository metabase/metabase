import { DataModelBreadcrumbs } from "metabase/data-studio/common/components/DataModelBreadcrumbs";
import { PublishedTableBreadcrumbs } from "metabase/data-studio/common/components/PublishedTableBreadcrumbs";
import type { DataTestRun, Table } from "metabase-types/api";

import type { TableItemTestUrls } from "../../hooks/use-table-item-test-urls";
import {
  TABLE_ITEMS,
  type TableItemId,
  type TableItemKind,
} from "../../table-items";
import type { DataTest, DataTestTab } from "../../types";
import { DataTestHeader } from "../DataTestHeader";

type TableItemTestHeaderProps = {
  readonly kind: TableItemKind;
  readonly item: { readonly id: TableItemId; readonly name: string };
  readonly table: Table;
  readonly test: DataTest;
  readonly urls: TableItemTestUrls;
  readonly selectedTab: DataTestTab;
  readonly run?: DataTestRun;
};

export function TableItemTestHeader({
  kind,
  item,
  table,
  test,
  urls,
  selectedTab,
  run,
}: TableItemTestHeaderProps) {
  const Breadcrumbs =
    urls.location === "data-model"
      ? DataModelBreadcrumbs
      : PublishedTableBreadcrumbs;

  return (
    <DataTestHeader
      data-testid={`${kind}-test-header`}
      test={test}
      testUrl={urls.getTestUrl(item.id, test.id)}
      runsUrl={urls.getTestRunsUrl(item.id, test.id)}
      selectedTab={selectedTab}
      run={run}
      renderBreadcrumbs={(testBreadcrumbs) => (
        <Breadcrumbs
          table={table}
          entityName={item.name}
          newEntityLabel={TABLE_ITEMS[kind].getNewItemLabel()}
          tableListUrl={urls.itemListUrl}
          entityUrl={urls.getTestListUrl(item.id)}
        >
          {testBreadcrumbs}
        </Breadcrumbs>
      )}
    />
  );
}
