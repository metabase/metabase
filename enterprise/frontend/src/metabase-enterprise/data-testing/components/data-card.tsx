import { t } from "ttag";

import { CodeEditor } from "metabase/common/components/CodeEditor";
import type { TestDataCardProps } from "metabase/ui";
import type { DataTestInputData } from "metabase-types/api";

import { formatValue } from "../utils";

export function renderTestSql(sql: string) {
  return <CodeEditor value={sql} language="sql" readOnly />;
}

export function getDataCardProps(
  name: string,
  data: DataTestInputData,
): Omit<TestDataCardProps, "icon" | "description"> {
  return {
    name,
    data,
    rowsLabel: t`Rows of ${name}`,
    emptyLabel: t`No rows`,
    formatValue,
    renderSql: renderTestSql,
  };
}
