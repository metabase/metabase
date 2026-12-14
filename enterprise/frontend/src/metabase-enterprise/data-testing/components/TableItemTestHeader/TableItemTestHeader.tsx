import { DataModelBreadcrumbs } from "metabase/data-studio/common/components/DataModelBreadcrumbs";
import { PublishedTableBreadcrumbs } from "metabase/data-studio/common/components/PublishedTableBreadcrumbs";
import type { DataTestRun, Table } from "metabase-types/api";

import type { TableItemTestUrls } from "../../hooks/use-table-item-test-urls";
import {
  TABLE_ITEMS,
  type TableItemId,
  type TableItemKind,
} from "../../table-items";
import type { DataTestByType, DataTestTab } from "../../types";
import { DataTestHeader } from "../DataTestHeader";

type TableItemTestHeaderProps<K extends TableItemKind> = {
  readonly kind: K;
  readonly item: { readonly id: TableItemId; readonly name: string };
  readonly table: Table;
  readonly test: DataTestByType[K];
  readonly urls: TableItemTestUrls;
  readonly selectedTab: DataTestTab;
  readonly run?: DataTestRun;
};

export function TableItemTestHeader<K extends TableItemKind>({
  kind,
  item,
  table,
  test,
  urls,
  selectedTab,
  run,
}: TableItemTestHeaderProps<K>) {
  const Breadcrumbs =
    urls.location === "data-model"
      ? DataModelBreadcrumbs
      : PublishedTableBreadcrumbs;

  return (
    <DataTestHeader
      testType={kind}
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
