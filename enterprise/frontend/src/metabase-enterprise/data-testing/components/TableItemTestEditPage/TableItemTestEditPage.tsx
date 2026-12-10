import { DataModelBreadcrumbs } from "metabase/data-studio/common/components/DataModelBreadcrumbs";
import { PublishedTableBreadcrumbs } from "metabase/data-studio/common/components/PublishedTableBreadcrumbs";

import { useRouteDataTestEdit } from "../../hooks/use-route-data-test-edit";
import { useRouteTableItem } from "../../hooks/use-route-table-item-test";
import { TABLE_ITEMS, type TableItemKind } from "../../table-items";
import { DataTestEditPage } from "../DataTestEditPage";

type TableItemTestEditPageProps = {
  readonly kind: TableItemKind;
};

export function TableItemTestEditPage({ kind }: TableItemTestEditPageProps) {
  const {
    itemId,
    item,
    table,
    urls,
    isLoading: isLoadingItem,
    error: itemError,
  } = useRouteTableItem(kind);
  const {
    isNew,
    test,
    isLoading: isLoadingTest,
    error: testError,
  } = useRouteDataTestEdit(kind, itemId);
  const hasSubject = item !== undefined && table !== undefined && urls !== null;

  return (
    <DataTestEditPage
      testType={kind}
      subject={hasSubject ? { item, table, urls } : undefined}
      subjectId={itemId}
      isNew={isNew}
      test={test}
      isLoading={isLoadingItem || isLoadingTest}
      error={itemError ?? testError}
      renderBreadcrumbs={({ item, table, urls }, testBreadcrumbs) => {
        const Breadcrumbs =
          urls.location === "data-model"
            ? DataModelBreadcrumbs
            : PublishedTableBreadcrumbs;
        return (
          <Breadcrumbs
            table={table}
            entityName={item.name}
            newEntityLabel={TABLE_ITEMS[kind].getNewItemLabel()}
            tableListUrl={urls.itemListUrl}
            entityUrl={urls.getTestListUrl(item.id)}
          >
            {testBreadcrumbs}
          </Breadcrumbs>
        );
      }}
    />
  );
}
